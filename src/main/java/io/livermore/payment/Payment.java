package io.livermore.payment;

import com.fasterxml.jackson.databind.JsonNode;
import io.livermore.config.Json;
import io.livermore.hsp.ChainConfig;
import io.livermore.hsp.HspGateway;
import io.livermore.receiver.Quote;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Lob;
import jakarta.persistence.PostLoad;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import jakarta.persistence.Version;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * Aggregate root of one agent payment. All state changes go through intention-revealing methods
 * that check the transition table ({@link PaymentStatus#canMoveTo}) and keep the invariants:
 * <ul>
 *   <li>a signature exists only for the currently locked quote and only after a human approved it;</li>
 *   <li>a new quote discards the previous approvals, signature and mandate;</li>
 *   <li>once SUBMITTING, the payment can never be submitted again.</li>
 * </ul>
 */
@Entity
@Table(name = "payment")
public class Payment {

    @Id
    private String id;
    @Column(nullable = false, unique = true)
    private String idempotencyKey;
    private String requestHash;
    @Version
    private long version;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private PaymentStatus status;
    /** Status as last read from / written to the DB; lets the journal tell transitions from notes. */
    @Transient
    private PaymentStatus persistedStatus;

    // A2A quote from the receiver agent
    @Lob
    private String task;
    private String receiverUrl;
    private String quoteId;
    private String merchantName;
    private String payTo;
    private BigDecimal amountUsd;

    // token chosen from get_chain_config
    private String network;
    private String chainId;
    private String coin;
    private String tokenAddress;
    private int tokenDecimals;
    private String protocol;

    // HSP identifiers (kept for recovery)
    private String flowId;
    private String paymentRequestId;
    private String paymentUrl;

    // locked quote (prepare_payment)
    private String payer;
    @Lob
    private String eip712Json;
    private String cartHash;
    private String tokenTotalRaw;
    private Instant quoteExpiresAt;
    @Lob
    private String paymentPayloadJson;
    @Lob
    private String paymentMandateContentsJson;
    private int prepareCount;

    // signing / submission
    private Instant signApprovedAt;
    @Lob
    private String signature;
    @Lob
    private String paymentMandateJson;
    private Instant submitApprovedAt;
    private Instant submitStartedAt;
    private int submitCalls;

    // gateway result
    private String hspStatus;
    @Lob
    private String hspStatusReason;
    private String txSignature;
    private Boolean attributionVerified;
    private Instant lastPolledAt;
    private boolean pendingReported;

    // on-chain receipt
    private String registryTxHash;

    @Lob
    private String lastError;
    private String chaosCrashAt;
    private Instant createdAt;
    private Instant updatedAt;

    protected Payment() {}

    // ------------------------------------------------------------------ creation

    static Payment fromQuote(String id, String idempotencyKey, String requestHash, String receiverUrl,
                             Quote quote, String merchantName, String chaosCrashAt, Instant now) {
        Payment p = new Payment();
        p.id = id;
        p.idempotencyKey = idempotencyKey;
        p.requestHash = requestHash;
        p.receiverUrl = receiverUrl;
        p.task = quote.task();
        p.quoteId = quote.quoteId();
        p.merchantName = merchantName;
        p.payTo = quote.payTo();
        p.amountUsd = quote.amountUsd();
        p.chaosCrashAt = chaosCrashAt;
        p.status = PaymentStatus.REQUESTED;
        p.createdAt = now;
        p.updatedAt = now;
        return p;
    }

    boolean sameRequest(String hash) {
        return requestHash == null || requestHash.equals(hash);
    }

    // ------------------------------------------------------------------ order

    void reject() {
        moveTo(PaymentStatus.REJECTED);
    }

    /** The gateway explicitly rejected create_order (e.g. invalid parameters): no order exists. */
    void orderRefused(String reason) {
        hspStatusReason = reason;
        moveTo(PaymentStatus.FAILED);
    }

    /** Returns true when this is a retry after an unknown create_order outcome. */
    boolean beginOrderCreation() {
        boolean retry = status == PaymentStatus.ORDER_CREATING;
        moveTo(PaymentStatus.ORDER_CREATING);
        return retry;
    }

    void orderCreated(ChainConfig.TokenOption token, HspGateway.OrderCreated order) {
        network = token.network();
        chainId = token.chainId();
        coin = token.coin();
        tokenAddress = token.address();
        tokenDecimals = token.decimals();
        protocol = token.protocol();
        flowId = order.flowId();
        paymentRequestId = order.paymentRequestId();
        paymentUrl = order.paymentUrl();
        moveTo(PaymentStatus.ORDER_CREATED);
    }

    // ------------------------------------------------------------------ quote

    void lockQuote(String payerAddress, HspGateway.Prepared q) {
        discardQuoteArtifacts();
        prepareCount++;
        payer = payerAddress;
        eip712Json = Json.write(q.eip712());
        cartHash = q.cartHash();
        tokenTotalRaw = q.tokenTotalRaw();
        quoteExpiresAt = Instant.parse(q.quoteExpiresAt());
        paymentPayloadJson = Json.write(q.paymentPayload());
        paymentMandateContentsJson = Json.write(q.paymentMandateContents());
        moveTo(PaymentStatus.AWAITING_SIGN_APPROVAL);
    }

    boolean quoteExpired(Instant now, Duration margin) {
        return quoteExpiresAt != null && !now.isBefore(quoteExpiresAt.minus(margin));
    }

    void expireQuote() {
        discardQuoteArtifacts();
        moveTo(PaymentStatus.QUOTE_EXPIRED);
    }

    /** Latest moment the signed authorization could still execute: quote expiry or the signed validBefore/deadline. */
    Instant signatureDeadline(Instant fallback) {
        Instant deadline = quoteExpiresAt == null ? fallback : quoteExpiresAt;
        if (eip712Json == null) {
            return deadline;
        }
        JsonNode msg = Json.parse(eip712Json).path("message");
        for (String field : new String[] {"validBefore", "deadline"}) {
            String v = Json.text(msg, field);
            if (v != null && v.matches("\\d{1,12}")) {
                Instant signed = Instant.ofEpochSecond(Long.parseLong(v));
                if (signed.isAfter(deadline)) {
                    deadline = signed;
                }
            }
        }
        return deadline;
    }

    private void discardQuoteArtifacts() {
        signApprovedAt = null;
        signature = null;
        paymentMandateJson = null;
        submitApprovedAt = null;
    }

    // ------------------------------------------------------------------ approvals and signing

    void approveSign(Instant now, String expectedTokenTotalRaw) {
        requireStatus(PaymentStatus.AWAITING_SIGN_APPROVAL);
        requireSameAmount(expectedTokenTotalRaw);
        signApprovedAt = now;
    }

    void withdrawSignApproval() {
        signApprovedAt = null;
    }

    boolean signApproved() {
        return signApprovedAt != null;
    }

    void signed(String walletSignature) {
        if (!signApproved()) {
            throw new IllegalStateException("refusing to store a signature without human approval");
        }
        signature = walletSignature;
        moveTo(PaymentStatus.SIGNED);
    }

    void mandateFinalized(JsonNode mandate) {
        paymentMandateJson = Json.write(mandate);
        moveTo(PaymentStatus.MANDATE_FINALIZED);
    }

    void awaitSubmitApproval() {
        moveTo(PaymentStatus.AWAITING_SUBMIT_APPROVAL);
    }

    void approveSubmit(Instant now, String expectedTokenTotalRaw) {
        requireStatus(PaymentStatus.AWAITING_SUBMIT_APPROVAL);
        requireSameAmount(expectedTokenTotalRaw);
        submitApprovedAt = now;
    }

    boolean submitApproved() {
        return submitApprovedAt != null;
    }

    // ------------------------------------------------------------------ submission and settlement

    /** The fence: after this is persisted, submit_payment is never called again for this payment. */
    void startSubmission(Instant now) {
        if (!submitApproved() || signature == null || paymentMandateJson == null) {
            throw new IllegalStateException("cannot submit without approval, signature and mandate");
        }
        submitStartedAt = now;
        submitCalls++;
        moveTo(PaymentStatus.SUBMITTING);
    }

    void submitted(String gatewayStatus) {
        hspStatus = gatewayStatus;
        moveTo(PaymentStatus.SUBMITTED);
    }

    void observe(HspGateway.QueryResult q, Instant now) {
        lastPolledAt = now;
        if (q.status() != null) {
            hspStatus = q.status();
        }
        if (q.statusReason() != null) {
            hspStatusReason = q.statusReason();
        }
        if (q.txSignature() != null && !q.txSignature().isBlank()) {
            txSignature = q.txSignature();
        }
        if (q.attributionVerified() != null) {
            attributionVerified = q.attributionVerified();
        }
    }

    /** Adopts the gateway's view if it moves us forward; returns false for no-ops and regressions. */
    boolean adoptGatewayStatus(PaymentStatus mapped) {
        if (mapped == status || !status.canMoveTo(mapped)) {
            return false;
        }
        moveTo(mapped);
        return true;
    }

    boolean pollDue(Instant now, Duration interval) {
        return lastPolledAt == null || !now.isBefore(lastPolledAt.plus(interval));
    }

    boolean pendingTooLong(Instant now, Duration after) {
        return !pendingReported && submitStartedAt != null && now.isAfter(submitStartedAt.plus(after));
    }

    void markPendingReported() {
        pendingReported = true;
    }

    void startOnchainRecord() {
        moveTo(PaymentStatus.RECORDING_ONCHAIN);
    }

    void onchainRecorded(String txHash) {
        registryTxHash = txHash;
        moveTo(PaymentStatus.RECORDED_ONCHAIN);
    }

    BigInteger tokenTotalRawValue() {
        return new BigInteger(tokenTotalRaw);
    }

    /** Human-readable token amount; display only, never used for signing. */
    String tokenAmount() {
        return tokenTotalRaw == null ? null
                : new BigDecimal(new BigInteger(tokenTotalRaw)).movePointLeft(tokenDecimals).toPlainString();
    }

    // ------------------------------------------------------------------ bookkeeping

    /** Returns true when the message differs from the last one (so it is worth logging). */
    boolean waitingOn(String message, Instant now) {
        boolean changed = !Objects.equals(message, lastError);
        lastError = message;
        updatedAt = now;
        return changed;
    }

    void clearChaos() {
        chaosCrashAt = null;
    }

    void touch(Instant now) {
        updatedAt = now;
    }

    /** Only for the journal after a merge of this detached instance. */
    void syncVersion(long v) {
        version = v;
    }

    PaymentStatus persistedStatus() {
        return persistedStatus;
    }

    void markPersisted() {
        persistedStatus = status;
    }

    @PostLoad
    void onLoad() {
        persistedStatus = status;
    }

    private void moveTo(PaymentStatus to) {
        if (!status.canMoveTo(to)) {
            throw new IllegalStateException("illegal transition " + status + " -> " + to + " for payment " + id);
        }
        status = to;
        lastError = null;
    }

    private void requireStatus(PaymentStatus expected) {
        if (status != expected) {
            throw new PaymentConflictException("payment is " + status + ", expected " + expected);
        }
    }

    /** The approver may pass the amount they saw; a re-quote in between makes the approval stale. */
    private void requireSameAmount(String expected) {
        if (expected != null && !expected.equals(tokenTotalRaw)) {
            throw new PaymentConflictException("token_total_raw changed to " + tokenTotalRaw
                    + " (re-quoted); review and approve again");
        }
    }

    // ------------------------------------------------------------------ read-only accessors

    public String getId() { return id; }
    public String getIdempotencyKey() { return idempotencyKey; }
    public long getVersion() { return version; }
    public PaymentStatus getStatus() { return status; }
    public String getTask() { return task; }
    public String getReceiverUrl() { return receiverUrl; }
    public String getQuoteId() { return quoteId; }
    public String getMerchantName() { return merchantName; }
    public String getPayTo() { return payTo; }
    public BigDecimal getAmountUsd() { return amountUsd; }
    public String getNetwork() { return network; }
    public String getChainId() { return chainId; }
    public String getCoin() { return coin; }
    public String getTokenAddress() { return tokenAddress; }
    public int getTokenDecimals() { return tokenDecimals; }
    public String getProtocol() { return protocol; }
    public String getFlowId() { return flowId; }
    public String getPaymentRequestId() { return paymentRequestId; }
    public String getPaymentUrl() { return paymentUrl; }
    public String getPayer() { return payer; }
    public String getEip712Json() { return eip712Json; }
    public String getCartHash() { return cartHash; }
    public String getTokenTotalRaw() { return tokenTotalRaw; }
    public Instant getQuoteExpiresAt() { return quoteExpiresAt; }
    public String getPaymentPayloadJson() { return paymentPayloadJson; }
    public String getPaymentMandateContentsJson() { return paymentMandateContentsJson; }
    public int getPrepareCount() { return prepareCount; }
    public Instant getSignApprovedAt() { return signApprovedAt; }
    public String getSignature() { return signature; }
    public String getPaymentMandateJson() { return paymentMandateJson; }
    public Instant getSubmitApprovedAt() { return submitApprovedAt; }
    public Instant getSubmitStartedAt() { return submitStartedAt; }
    public int getSubmitCalls() { return submitCalls; }
    public String getHspStatus() { return hspStatus; }
    public String getHspStatusReason() { return hspStatusReason; }
    public String getTxSignature() { return txSignature; }
    public Boolean getAttributionVerified() { return attributionVerified; }
    public String getRegistryTxHash() { return registryTxHash; }
    public String getLastError() { return lastError; }
    public String getChaosCrashAt() { return chaosCrashAt; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
}
