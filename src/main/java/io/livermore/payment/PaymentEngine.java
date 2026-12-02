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
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * The payment state machine. Rules:
 * 1. Persist the next state BEFORE each external call that has side effects.
 * 2. From SUBMITTING on, never call submit_payment again; only query_payment.
 * 3. A new quote always needs a new human approval and a new signature.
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

    private final PaymentRepository payments;
    private final PaymentEventRepository events;
    private final HspGateway hsp;
    private final PayerWallet wallet;
    private final BalanceChecker balances;
    private final SettlementRegistryClient registry;
    private final Chaos chaos;
    private final LivermoreProperties props;
    private final Clock clock;
    private final ConcurrentHashMap<String, ReentrantLock> locks = new ConcurrentHashMap<>();

    public PaymentEngine(PaymentRepository payments, PaymentEventRepository events, HspGateway hsp,
                         PayerWallet wallet, BalanceChecker balances, SettlementRegistryClient registry,
                         Chaos chaos, LivermoreProperties props, Clock clock) {
        this.payments = payments;
        this.events = events;
        this.hsp = hsp;
        this.wallet = wallet;
        this.balances = balances;
        this.registry = registry;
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

    public Payment approveSign(String id, String expectedTokenTotalRaw) {
        return withLock(id, true, pid -> {
            Payment p = load(pid);
            requireStatus(p, PaymentStatus.AWAITING_SIGN_APPROVAL);
            requireSameAmount(p, expectedTokenTotalRaw);
            p.setSignApprovedAt(clock.instant());
            note(p, "human approved SIGNING: pay_to=" + p.getPayTo() + " payer=" + p.getPayer()
                    + " token_total_raw=" + p.getTokenTotalRaw());
            return drive(pid);
        });
    }

    public Payment approveSubmit(String id, String expectedTokenTotalRaw) {
        return withLock(id, true, pid -> {
            Payment p = load(pid);
            requireStatus(p, PaymentStatus.AWAITING_SUBMIT_APPROVAL);
            requireSameAmount(p, expectedTokenTotalRaw);
            p.setSubmitApprovedAt(clock.instant());
            note(p, "human approved SUBMISSION: pay_to=" + p.getPayTo() + " payer=" + p.getPayer()
                    + " token_total_raw=" + p.getTokenTotalRaw());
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
            Payment p = load(id);
            boolean progressed;
            try {
                progressed = step(p);
            } catch (HspException e) {
                progressed = onHspError(load(id), e);
            } catch (RuntimeException e) {
                log.warn("payment {} step failed in {}: {}", id, p.getStatus(), e.toString());
                recordError(load(id), e.getMessage());
                progressed = false;
            }
            if (!progressed) {
                break;
            }
        }
        return load(id);
    }

    /** One transition. Returns true when the next step can run right away. */
    private boolean step(Payment p) {
        return switch (p.getStatus()) {
            case REQUESTED, ORDER_CREATING -> createOrder(p);
            case ORDER_CREATED, QUOTE_EXPIRED -> prepare(p);
            case AWAITING_SIGN_APPROVAL -> sign(p);
            case SIGNED -> finalizeMandate(p);
            case MANDATE_FINALIZED -> {
                transition(p, PaymentStatus.AWAITING_SUBMIT_APPROVAL, "waiting for human approval to submit");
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
        boolean retry = p.getStatus() == PaymentStatus.ORDER_CREATING;
        transition(p, PaymentStatus.ORDER_CREATING, retry
                ? "create_order outcome unknown (crash/timeout); creating the order again. No funds can move "
                  + "without a payer signature, so at worst an unpaid order is orphaned"
                : "calling get_chain_config + create_order");
        ChainConfig.TokenOption token = hsp.getChainConfig().select(props.hsp().preferredCoin());
        p.setNetwork(token.network());
        p.setChainId(token.chainId());
        p.setCoin(token.coin());
        p.setTokenAddress(token.address());
        p.setTokenDecimals(token.decimals());
        p.setProtocol(token.protocol());
        JsonNode cart = CartMandateBuilder.build(p.getId(), p.getTask(), p.getAmountUsd(), p.getPayTo(), token, clock.instant());
        HspGateway.OrderCreated order = hsp.createOrder(p.getMerchantName(), p.getPayTo(), cart);
        p.setFlowId(order.flowId());
        p.setPaymentRequestId(order.paymentRequestId());
        p.setPaymentUrl(order.paymentUrl());
        transition(p, PaymentStatus.ORDER_CREATED, "order created flow_id=" + order.flowId()
                + " payment_request_id=" + order.paymentRequestId() + " (" + token.coin() + " on " + token.network() + ")");
        return true;
    }

    private boolean prepare(Payment p) {
        String payer = wallet.address();
        HspGateway.Prepared q = hsp.preparePayment(p.getFlowId(), payer, p.getProtocol());
        p.discardQuoteArtifacts();
        p.incPrepareCount();
        p.setPayer(payer);
        p.setEip712Json(Json.write(q.eip712()));
        p.setCartHash(q.cartHash());
        p.setTokenTotalRaw(q.tokenTotalRaw());
        p.setQuoteExpiresAt(Instant.parse(q.quoteExpiresAt()));
        p.setPaymentPayloadJson(Json.write(q.paymentPayload()));
        p.setPaymentMandateContentsJson(Json.write(q.paymentMandateContents()));

        Optional<String> violation = PaymentPolicy.check(p, q, props.payer());
        if (violation.isPresent()) {
            transition(p, PaymentStatus.REJECTED, "payer policy refused the quote: " + violation.get());
            return false;
        }
        transition(p, PaymentStatus.AWAITING_SIGN_APPROVAL, "quote locked (#" + p.getPrepareCount() + "): token_total_raw="
                + p.getTokenTotalRaw() + " (" + PaymentPolicy.human(p) + " " + p.getCoin() + ") expires " + p.getQuoteExpiresAt()
                + "; waiting for human approval to sign");
        return true;
    }

    private boolean sign(Payment p) {
        if (quoteExpired(p)) {
            return expire(p, "quote expired before signing");
        }
        if (p.getSignApprovedAt() == null) {
            if (!props.payer().autoApprove()) {
                return false; // human gate
            }
            p.setSignApprovedAt(clock.instant());
            note(p, "AUTO-APPROVED signing under cap (demo setting)");
        }
        Optional<BigInteger> balance = balances.balanceOf(p.getTokenAddress(), p.getPayer());
        if (balance.isPresent() && balance.get().compareTo(new BigInteger(p.getTokenTotalRaw())) < 0) {
            p.setSignApprovedAt(null);
            recordError(p, "payer balance " + balance.get() + " < token_total_raw " + p.getTokenTotalRaw()
                    + "; fund the wallet, then approve again");
            return false;
        }
        String signature = wallet.signTypedData(Json.parse(p.getEip712Json()));
        p.setSignature(signature);
        transition(p, PaymentStatus.SIGNED, "signed eip712 " + Json.parse(p.getEip712Json()).path("primaryType").asText()
                + " as " + p.getPayer() + (balance.isPresent() ? " (balance ok: " + balance.get() + ")" : " (balance check not configured)"));
        chaos.maybeCrash(p, Chaos.AFTER_SIGN, () -> clearChaos(p));
        return true;
    }

    private boolean finalizeMandate(Payment p) {
        if (quoteExpired(p)) {
            return expire(p, "quote expired before finalize_payment");
        }
        JsonNode mandate = hsp.finalizePayment(p.getSignature(), Json.parse(p.getPaymentPayloadJson()),
                Json.parse(p.getPaymentMandateContentsJson()), p.getCartHash());
        p.setPaymentMandateJson(Json.write(mandate));
        transition(p, PaymentStatus.MANDATE_FINALIZED, "finalize_payment returned payment_mandate_json");
        return true;
    }

    private boolean submit(Payment p) {
        if (quoteExpired(p)) {
            return expire(p, "quote expired before submission");
        }
        if (p.getSubmitApprovedAt() == null) {
            if (!props.payer().autoApprove()) {
                return false; // human gate
            }
            p.setSubmitApprovedAt(clock.instant());
            note(p, "AUTO-APPROVED submission under cap (demo setting)");
        }
        // Fence first: once this row says SUBMITTING, no code path will call submit_payment again.
        p.setSubmitStartedAt(clock.instant());
        p.incSubmitCalls();
        transition(p, PaymentStatus.SUBMITTING, "SUBMITTING persisted; calling submit_payment once");
        chaos.maybeCrash(p, Chaos.BEFORE_SUBMIT, () -> clearChaos(p));

        HspGateway.SubmitResult r = hsp.submitPayment(Json.parse(p.getPaymentMandateJson()));

        chaos.maybeCrash(p, Chaos.AFTER_SUBMIT, () -> clearChaos(p));
        p.setHspStatus(r.status());
        transition(p, PaymentStatus.SUBMITTED, "submit_payment returned " + r.status() + " (not final)");
        return true;
    }

    /**
     * We persisted SUBMITTING but never saw the answer. Query only. If the gateway has the payment,
     * adopt its status. If it explicitly has none, wait until the signed authorization can no
     * longer execute, then re-quote.
     */
    private boolean resolveInDoubtSubmit(Payment p) {
        HspGateway.QueryResult q;
        try {
            q = hsp.queryPayment(p.getFlowId(), p.getPaymentRequestId(), p.getMerchantName());
        } catch (HspException e) {
            if (!e.looksLikeNotFound()) {
                throw e;
            }
            q = new HspGateway.QueryResult(false, null, null, null, null, null, null);
        }
        p.setLastPolledAt(clock.instant());
        if (q.found()) {
            apply(p, q);
            PaymentStatus mapped = HspStatuses.map(q.status());
            if (mapped == null) {
                recordError(p, "submit in doubt; gateway reports unrecognized status '" + q.status() + "', still querying");
                return false;
            }
            transition(p, mapped, "RECOVERED: gateway already has this payment (" + q.status()
                    + "); submit_payment NOT called again");
            return mapped != PaymentStatus.FAILED;
        }
        Instant deadline = signatureDeadline(p).plus(SUBMIT_GRACE);
        if (clock.instant().isBefore(deadline)) {
            recordError(p, "submit in doubt and gateway has no payment yet; waiting until " + deadline
                    + " (signature expiry + grace) before re-quoting. Not resubmitting.");
            return false;
        }
        return expire(p, "gateway never received the submission and the signed authorization expired at "
                + signatureDeadline(p) + "; it can no longer execute, so re-quoting is safe");
    }

    private boolean poll(Payment p) {
        Instant now = clock.instant();
        if (p.getLastPolledAt() != null && now.isBefore(p.getLastPolledAt().plus(props.hsp().pollInterval()))) {
            return false;
        }
        HspGateway.QueryResult q = hsp.queryPayment(p.getFlowId(), p.getPaymentRequestId(), p.getMerchantName());
        p.setLastPolledAt(now);
        apply(p, q);
        PaymentStatus mapped = q.found() ? HspStatuses.map(q.status()) : null;
        if (mapped == null) {
            recordError(p, "query_payment returned unrecognized status '" + q.status() + "'; still polling the same payment");
            return false;
        }
        if (mapped == p.getStatus()) {
            if (!p.isPendingReported() && p.getSubmitStartedAt() != null
                    && now.isAfter(p.getSubmitStartedAt().plus(props.hsp().pendingAfter()))) {
                p.setPendingReported(true);
                note(p, "Pending confirmation: flow_id=" + p.getFlowId() + " payment_request_id=" + p.getPaymentRequestId());
            } else {
                persist(p);
            }
            return false;
        }
        String reason = mapped == PaymentStatus.FAILED ? " reason=" + q.statusReason() : "";
        transition(p, mapped, "gateway status " + q.status() + reason
                + (mapped == PaymentStatus.SAFE ? " (on-chain, half confirmations, NOT final)" : "")
                + (mapped == PaymentStatus.FINALIZED ? " (final) tx=" + p.getTxSignature() : ""));
        return mapped == PaymentStatus.FINALIZED;
    }

    private boolean startOnchainRecord(Payment p) {
        if (!registry.enabled()) {
            return false;
        }
        transition(p, PaymentStatus.RECORDING_ONCHAIN, "recording receipt in LivermoreSettlementRegistry " + registry.registryAddress());
        return true;
    }

    private boolean recordOnchain(Payment p) {
        if (registry.isRecorded(p.getPaymentRequestId())) {
            transition(p, PaymentStatus.RECORDED_ONCHAIN, "receipt already on-chain (earlier attempt landed); not sending again");
            return false;
        }
        String tx = registry.record(p.getPaymentRequestId(), p.getPayer(), p.getPayTo(),
                new BigInteger(p.getTokenTotalRaw()), p.getTxSignature(), p.getNetwork());
        p.setRegistryTxHash(tx);
        transition(p, PaymentStatus.RECORDED_ONCHAIN, "receipt recorded on HSK Chain: " + registry.explorerTx(tx));
        return false;
    }

    // ---------------------------------------------------------------- errors

    private boolean onHspError(Payment p, HspException e) {
        if (e.isQuoteExpired() && !PaymentStatus.SUBMIT_FENCED.contains(p.getStatus())) {
            return expire(p, "gateway reported quote expired (" + e.code() + ")");
        }
        if (e.isQuoteExpired() && p.getStatus() == PaymentStatus.SUBMITTING) {
            // The gateway answered: it refused this submission. The authorization was not executed.
            return expire(p, "submit_payment rejected with " + e.code() + " (quote expired); re-quoting");
        }
        String prefix = p.getStatus() == PaymentStatus.SUBMITTING
                ? "submit outcome uncertain; will only query_payment from now on: "
                : "HSP error (" + e.code() + (e.uncertain() ? ", outcome unknown" : "") + "): ";
        recordError(p, prefix + e.getMessage());
        return false;
    }

    private boolean expire(Payment p, String why) {
        p.discardQuoteArtifacts();
        transition(p, PaymentStatus.QUOTE_EXPIRED, why + "; old signature discarded, a new quote needs new approvals");
        return true;
    }

    // ---------------------------------------------------------------- helpers

    private boolean quoteExpired(Payment p) {
        return p.getQuoteExpiresAt() != null && !clock.instant().isBefore(p.getQuoteExpiresAt().minus(EXPIRY_MARGIN));
    }

    /** Latest moment the signed authorization could still execute: quote expiry or the signed validBefore/deadline. */
    Instant signatureDeadline(Payment p) {
        Instant deadline = p.getQuoteExpiresAt() == null ? clock.instant() : p.getQuoteExpiresAt();
        if (p.getEip712Json() != null) {
            JsonNode msg = Json.parse(p.getEip712Json()).path("message");
            for (String f : new String[] {"validBefore", "deadline"}) {
                String v = Json.text(msg, f);
                if (v != null && v.matches("\\d{1,12}")) {
                    Instant signed = Instant.ofEpochSecond(Long.parseLong(v));
                    if (signed.isAfter(deadline)) {
                        deadline = signed;
                    }
                }
            }
        }
        return deadline;
    }

    private void apply(Payment p, HspGateway.QueryResult q) {
        if (q.status() != null) {
            p.setHspStatus(q.status());
        }
        if (q.statusReason() != null) {
            p.setHspStatusReason(q.statusReason());
        }
        if (q.txSignature() != null && !q.txSignature().isBlank()) {
            p.setTxSignature(q.txSignature());
        }
        if (q.attributionVerified() != null) {
            p.setAttributionVerified(q.attributionVerified());
        }
    }

    private void transition(Payment p, PaymentStatus to, String note) {
        PaymentStatus from = p.getStatus();
        p.setStatus(to);
        p.setLastError(null);
        p.setUpdatedAt(clock.instant());
        persist(p);
        events.save(new PaymentEvent(p.getId(), from, to, note));
        log.info("[{}] {} -> {} : {}", shortId(p), from, to, note);
    }

    private void note(Payment p, String note) {
        p.setUpdatedAt(clock.instant());
        persist(p);
        events.save(new PaymentEvent(p.getId(), p.getStatus(), p.getStatus(), note));
        log.info("[{}] {} : {}", shortId(p), p.getStatus(), note);
    }

    private void recordError(Payment p, String message) {
        boolean changed = !Objects.equals(message, p.getLastError());
        p.setLastError(message);
        p.setUpdatedAt(clock.instant());
        persist(p);
        if (changed) {
            events.save(new PaymentEvent(p.getId(), p.getStatus(), p.getStatus(), "WAIT/ERROR: " + message));
            log.warn("[{}] {} : {}", shortId(p), p.getStatus(), message);
        }
    }

    private void clearChaos(Payment p) {
        p.setChaosCrashAt(null);
        persist(p);
    }

    /**
     * Commits immediately (no surrounding transaction). The repository returns a merged copy with
     * the new @Version; the caller keeps working on {@code p}, so its version is synced.
     */
    private void persist(Payment p) {
        p.syncVersion(payments.saveAndFlush(p).getVersion());
    }

    private Payment load(String id) {
        return payments.findById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "payment " + id));
    }

    private static void requireStatus(Payment p, PaymentStatus expected) {
        if (p.getStatus() != expected) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "payment is " + p.getStatus() + ", expected " + expected);
        }
    }

    /** The approver may pass the amount they saw; a re-quote in between makes the approval stale. */
    private static void requireSameAmount(Payment p, String expected) {
        if (expected != null && !expected.equals(p.getTokenTotalRaw())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "token_total_raw changed to "
                    + p.getTokenTotalRaw() + " (re-quoted); review and approve again");
        }
    }

    private static String shortId(Payment p) {
        return p.getId().substring(0, 8);
    }
}
