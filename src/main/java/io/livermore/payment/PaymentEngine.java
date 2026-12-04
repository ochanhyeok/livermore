package io.livermore.payment;

import com.fasterxml.jackson.databind.JsonNode;
import io.livermore.chain.SettlementRegistryClient;
import io.livermore.config.Json;
import io.livermore.config.LivermoreProperties;
import io.livermore.hsp.CartMandateBuilder;
import io.livermore.hsp.ChainConfig;
import io.livermore.hsp.HspException;
import io.livermore.hsp.HspGateway;
import io.livermore.wallet.BalanceChecker;
import io.livermore.wallet.PayerWallet;
import java.math.BigInteger;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Orchestrates external calls around the {@link Payment} aggregate. Rules:
 * 1. Persist the next state BEFORE each external call that has side effects.
 * 2. From SUBMITTING on, never call submit_payment again; only query_payment.
 * 3. A new quote always needs a new human approval and a new signature (enforced by Payment).
 * One payment is driven by one thread at a time (per-payment lock).
 */
@Service
public class PaymentEngine {

    private static final Logger log = LoggerFactory.getLogger(PaymentEngine.class);
    /** Refuse to sign or submit this close to quote expiry. */
    static final Duration EXPIRY_MARGIN = Duration.ofSeconds(15);
    /** Wait this long past the signature deadline before concluding a submit never landed. */
    static final Duration SUBMIT_GRACE = Duration.ofSeconds(60);
    private static final int MAX_STEPS = 25;

    private final PaymentJournal journal;
    private final HspGateway hsp;
    private final PayerWallet wallet;
    private final BalanceChecker balances;
    private final SettlementRegistryClient registry;
    private final PayerPolicy policy;
    private final Chaos chaos;
    private final LivermoreProperties props;
    private final Clock clock;
    private final ConcurrentHashMap<String, ReentrantLock> locks = new ConcurrentHashMap<>();

    public PaymentEngine(PaymentJournal journal, HspGateway hsp, PayerWallet wallet, BalanceChecker balances,
                         SettlementRegistryClient registry, PayerPolicy policy, Chaos chaos,
                         LivermoreProperties props, Clock clock) {
        this.journal = journal;
        this.hsp = hsp;
        this.wallet = wallet;
        this.balances = balances;
        this.registry = registry;
        this.policy = policy;
        this.chaos = chaos;
        this.props = props;
        this.clock = clock;
    }

    // ---------------------------------------------------------------- entry points

    public Payment advance(String id) {
        return withLock(id, true, this::drive);
    }

    /** Used by the background worker: skips the payment if someone else is driving it. */
    public Optional<Payment> tryAdvance(String id) {
        return Optional.ofNullable(withLock(id, false, this::drive));
    }

    public boolean needsBackgroundWork(Payment p) {
        if (p.getStatus() == PaymentStatus.FINALIZED) {
            return registry.enabled();
        }
        return PaymentStatus.AUTOMATIC.contains(p.getStatus());
    }

    public Payment approveSign(String id, String expectedTokenTotalRaw) {
        return withLock(id, true, pid -> {
            Payment p = journal.load(pid);
            p.approveSign(clock.instant(), expectedTokenTotalRaw);
            journal.commit(p, "human approved SIGNING: " + reviewLine(p));
            return drive(pid);
        });
    }

    public Payment approveSubmit(String id, String expectedTokenTotalRaw) {
        return withLock(id, true, pid -> {
            Payment p = journal.load(pid);
            p.approveSubmit(clock.instant(), expectedTokenTotalRaw);
            journal.commit(p, "human approved SUBMISSION: " + reviewLine(p));
            return drive(pid);
        });
    }

    // ---------------------------------------------------------------- driver

    private Payment withLock(String id, boolean wait, Function<String, Payment> body) {
        ReentrantLock lock = locks.computeIfAbsent(id, k -> new ReentrantLock());
        if (wait) {
            lock.lock();
        } else if (!lock.tryLock()) {
            return null;
        }
        try {
            return body.apply(id);
        } finally {
            lock.unlock();
        }
    }

    private Payment drive(String id) {
        for (int i = 0; i < MAX_STEPS; i++) {
            boolean progressed;
            try {
                progressed = step(journal.load(id));
            } catch (HspException e) {
                progressed = onHspError(journal.load(id), e);
            } catch (RuntimeException e) {
                log.warn("payment {} step failed: {}", id, e.toString());
                journal.waiting(journal.load(id), e.getMessage());
                progressed = false;
            }
            if (!progressed) {
                break;
            }
        }
        return journal.load(id);
    }

    /** One transition. Returns true when the next step can run right away. */
    private boolean step(Payment p) {
        return switch (p.getStatus()) {
            case REQUESTED, ORDER_CREATING -> createOrder(p);
            case ORDER_CREATED, QUOTE_EXPIRED -> prepare(p);
            case AWAITING_SIGN_APPROVAL -> sign(p);
            case SIGNED -> finalizeMandate(p);
            case MANDATE_FINALIZED -> {
                p.awaitSubmitApproval();
                journal.commit(p, "waiting for human approval to submit");
                yield true;
            }
            case AWAITING_SUBMIT_APPROVAL -> submit(p);
            case SUBMITTING -> resolveInDoubtSubmit(p);
            case SUBMITTED, SAFE -> poll(p);
            case FINALIZED -> startOnchainRecord(p);
            case RECORDING_ONCHAIN -> recordOnchain(p);
            case RECORDED_ONCHAIN, FAILED, REJECTED -> false;
        };
    }

    // ---------------------------------------------------------------- steps

    private boolean createOrder(Payment p) {
        boolean retry = p.beginOrderCreation();
        journal.commit(p, retry
                ? "create_order outcome unknown (crash/timeout); creating the order again. No funds can move "
                  + "without a payer signature, so at worst an unpaid order is orphaned"
                : "calling get_chain_config + create_order");
        ChainConfig.TokenOption token = hsp.getChainConfig().select(props.hsp().preferredTokenAddress(), props.hsp().preferredCoin());
        JsonNode cart = CartMandateBuilder.build(p.getId(), p.getTask(), p.getAmountUsd(), p.getPayTo(), token, clock.instant());
        HspGateway.OrderCreated order = hsp.createOrder(p.getMerchantName(), p.getPayTo(), cart);
        p.orderCreated(token, order);
        journal.commit(p, "order created flow_id=" + order.flowId() + " payment_request_id=" + order.paymentRequestId()
                + " (" + token.coin() + " on " + token.network() + ", " + token.protocol() + ")");
        return true;
    }

    private boolean prepare(Payment p) {
        String payer = wallet.address();
        HspGateway.Prepared q = hsp.preparePayment(p.getFlowId(), payer, p.getProtocol());
        Optional<String> refusal = policy.refuseLockedQuote(p, payer, q);
        if (refusal.isPresent()) {
            p.reject();
            journal.commit(p, "payer policy refused the locked quote: " + refusal.get());
            return false;
        }
        p.lockQuote(payer, q);
        journal.commit(p, "quote locked (#" + p.getPrepareCount() + "): token_total_raw=" + p.getTokenTotalRaw()
                + " (" + p.tokenAmount() + " " + p.getCoin() + ") expires " + p.getQuoteExpiresAt()
                + "; waiting for human approval to sign");
        return true;
    }

    private boolean sign(Payment p) {
        if (p.quoteExpired(clock.instant(), EXPIRY_MARGIN)) {
            return expire(p, "quote expired before signing");
        }
        if (!p.signApproved() && !autoApprove(p, "signing")) {
            return false; // human gate
        }
        Optional<BigInteger> balance = balances.balanceOf(p.getTokenAddress(), p.getPayer());
        if (balance.isPresent() && balance.get().compareTo(p.tokenTotalRawValue()) < 0) {
            p.withdrawSignApproval();
            journal.waiting(p, "payer balance " + balance.get() + " < token_total_raw " + p.getTokenTotalRaw()
                    + "; fund the wallet, then approve again");
            return false;
        }
        p.signed(wallet.signTypedData(Json.parse(p.getEip712Json())));
        journal.commit(p, "signed eip712 " + Json.parse(p.getEip712Json()).path("primaryType").asText() + " as " + p.getPayer()
                + balance.map(b -> " (balance ok: " + b + ")").orElse(" (balance check not configured)"));
        chaos.maybeCrash(p, Chaos.AFTER_SIGN, () -> clearChaos(p));
        return true;
    }

    private boolean finalizeMandate(Payment p) {
        if (p.quoteExpired(clock.instant(), EXPIRY_MARGIN)) {
            return expire(p, "quote expired before finalize_payment");
        }
        JsonNode mandate = hsp.finalizePayment(p.getSignature(), Json.parse(p.getPaymentPayloadJson()),
                Json.parse(p.getPaymentMandateContentsJson()), p.getCartHash());
        p.mandateFinalized(mandate);
        journal.commit(p, "finalize_payment returned payment_mandate_json");
        return true;
    }

    private boolean submit(Payment p) {
        if (p.quoteExpired(clock.instant(), EXPIRY_MARGIN)) {
            return expire(p, "quote expired before submission");
        }
        if (!p.submitApproved() && !autoApprove(p, "submission")) {
            return false; // human gate
        }
        // Fence first: once this row says SUBMITTING, no code path calls submit_payment again.
        p.startSubmission(clock.instant());
        journal.commit(p, "SUBMITTING persisted; calling submit_payment once");
        chaos.maybeCrash(p, Chaos.BEFORE_SUBMIT, () -> clearChaos(p));

        HspGateway.SubmitResult r = hsp.submitPayment(Json.parse(p.getPaymentMandateJson()));

        chaos.maybeCrash(p, Chaos.AFTER_SUBMIT, () -> clearChaos(p));
        p.submitted(r.status());
        journal.commit(p, "submit_payment returned " + r.status() + " (not final)");
        return true;
    }

    /**
     * SUBMITTING was persisted but the answer was never seen. Query only. If the gateway has the
     * payment, adopt its status. If it explicitly has none, wait until the signed authorization
     * can no longer execute, then re-quote.
     */
    private boolean resolveInDoubtSubmit(Payment p) {
        HspGateway.QueryResult q = queryTreatingNotFoundAsAbsent(p);
        Instant now = clock.instant();
        p.observe(q, now);
        if (q.found()) {
            PaymentStatus mapped = HspStatuses.map(q.status());
            if (mapped == null || !p.adoptGatewayStatus(mapped)) {
                journal.waiting(p, "submit in doubt; gateway reports '" + q.status() + "', still querying (not resubmitting)");
                return false;
            }
            journal.commit(p, "RECOVERED: gateway already has this payment (" + q.status() + "); submit_payment NOT called again");
            return p.getStatus() != PaymentStatus.FAILED;
        }
        Instant deadline = p.signatureDeadline(now).plus(SUBMIT_GRACE);
        if (now.isBefore(deadline)) {
            journal.waiting(p, "submit in doubt and gateway has no payment yet; waiting until " + deadline
                    + " (signature expiry + grace) before re-quoting. Not resubmitting.");
            return false;
        }
        return expire(p, "gateway never received the submission and the signed authorization expired at "
                + p.signatureDeadline(now) + ", so it can no longer execute; re-quoting is safe");
    }

    private boolean poll(Payment p) {
        Instant now = clock.instant();
        if (!p.pollDue(now, props.hsp().pollInterval())) {
            return false;
        }
        HspGateway.QueryResult q = hsp.queryPayment(p.getFlowId(), p.getPaymentRequestId(), p.getMerchantName());
        p.observe(q, now);
        PaymentStatus mapped = q.found() ? HspStatuses.map(q.status()) : null;
        if (mapped == null) {
            journal.waiting(p, "query_payment returned unrecognized status '" + q.status() + "'; still polling the same payment");
            return false;
        }
        if (!p.adoptGatewayStatus(mapped)) {
            if (p.pendingTooLong(now, props.hsp().pendingAfter())) {
                p.markPendingReported();
                journal.commit(p, "Pending confirmation: flow_id=" + p.getFlowId() + " payment_request_id=" + p.getPaymentRequestId());
            } else {
                journal.save(p);
            }
            return false;
        }
        journal.commit(p, "gateway status " + q.status()
                + switch (p.getStatus()) {
                    case SAFE -> " (on-chain, half confirmations, NOT final)";
                    case FINALIZED -> " (final)" + (p.getTxSignature() != null ? " tx=" + p.getTxSignature() : " (no tx hash returned)");
                    case FAILED -> " reason=" + q.statusReason();
                    default -> "";
                });
        return p.getStatus() == PaymentStatus.FINALIZED;
    }

    private boolean startOnchainRecord(Payment p) {
        if (!registry.enabled()) {
            return false;
        }
        p.startOnchainRecord();
        journal.commit(p, "recording receipt in LivermoreSettlementRegistry " + registry.registryAddress());
        return true;
    }

    private boolean recordOnchain(Payment p) {
        if (registry.isRecorded(p.getPaymentRequestId())) {
            p.onchainRecorded(p.getRegistryTxHash());
            journal.commit(p, "receipt already on-chain (an earlier attempt landed); not sending again");
            return false;
        }
        // Receipts of mock payments are labelled so they can never be mistaken for real settlements.
        String network = "mock".equals(hsp.mode()) ? "mock:" + p.getNetwork() : p.getNetwork();
        String tx = registry.record(p.getPaymentRequestId(), p.getPayer(), p.getPayTo(),
                p.tokenTotalRawValue(), p.getTxSignature(), network);
        p.onchainRecorded(tx);
        journal.commit(p, "receipt recorded on HSK Chain: " + registry.explorerTx(tx));
        return false;
    }

    // ---------------------------------------------------------------- errors

    private boolean onHspError(Payment p, HspException e) {
        if (e.isQuoteExpired() && (!p.getStatus().submitFenced() || p.getStatus() == PaymentStatus.SUBMITTING)) {
            // Before the fence, or the gateway explicitly refused this submission: nothing executed.
            return expire(p, "gateway reported quote expired (" + e.code() + ")");
        }
        if (p.getStatus() == PaymentStatus.ORDER_CREATING && !e.uncertain()) {
            // A definite answer (e.g. 400 invalid parameters) means no order exists. Retrying the same
            // request would only hit the gateway again with the same result.
            p.orderRefused(e.getMessage());
            journal.commit(p, "gateway refused create_order; no order was created, not retrying: " + e.getMessage());
            return false;
        }
        String prefix = p.getStatus() == PaymentStatus.SUBMITTING
                ? "submit outcome uncertain; will only query_payment from now on: "
                : "HSP error (" + e.code() + (e.uncertain() ? ", outcome unknown" : "") + "): ";
        journal.waiting(p, prefix + e.getMessage());
        return false;
    }

    private boolean expire(Payment p, String why) {
        p.expireQuote();
        journal.commit(p, why + "; old signature discarded, a new quote needs new approvals");
        return true;
    }

    // ---------------------------------------------------------------- helpers

    private HspGateway.QueryResult queryTreatingNotFoundAsAbsent(Payment p) {
        try {
            return hsp.queryPayment(p.getFlowId(), p.getPaymentRequestId(), p.getMerchantName());
        } catch (HspException e) {
            if (!e.looksLikeNotFound()) {
                throw e;
            }
            return new HspGateway.QueryResult(false, null, null, null, null, null, null);
        }
    }

    private boolean autoApprove(Payment p, String what) {
        if (!props.payer().autoApprove()) {
            return false;
        }
        Instant now = clock.instant();
        if ("signing".equals(what)) {
            p.approveSign(now, null);
        } else {
            p.approveSubmit(now, null);
        }
        journal.commit(p, "AUTO-APPROVED " + what + " under cap (demo setting): " + reviewLine(p));
        return true;
    }

    private void clearChaos(Payment p) {
        p.clearChaos();
        journal.save(p);
    }

    private static String reviewLine(Payment p) {
        return "pay_to=" + p.getPayTo() + " payer=" + p.getPayer() + " token_total_raw=" + p.getTokenTotalRaw();
    }
}
