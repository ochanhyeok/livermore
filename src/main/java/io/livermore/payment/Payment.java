package io.livermore.payment;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.math.BigDecimal;
import java.time.Instant;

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

    // A2A quote from the receiver agent
    @Lob
    private String task;
    private String receiverUrl;
    private String quoteId;
    private String merchantName;
    private String payTo;
    private BigDecimal amountUsd;

    // chain config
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

    public Payment(String id, String idempotencyKey, String requestHash, String task, String receiverUrl) {
        this.id = id;
        this.idempotencyKey = idempotencyKey;
        this.requestHash = requestHash;
        this.task = task;
        this.receiverUrl = receiverUrl;
        this.status = PaymentStatus.REQUESTED;
        this.createdAt = Instant.now();
        this.updatedAt = this.createdAt;
    }

    /** Drops everything tied to one quote: a new quote needs a new approval and a new signature. */
    public void discardQuoteArtifacts() {
        signApprovedAt = null;
        signature = null;
        paymentMandateJson = null;
        submitApprovedAt = null;
    }

    public String getId() { return id; }
    public String getIdempotencyKey() { return idempotencyKey; }
    public String getRequestHash() { return requestHash; }
    public long getVersion() { return version; }
    /** Only for the repository wrapper after a merge of this detached instance. */
    void syncVersion(long v) { this.version = v; }
    public PaymentStatus getStatus() { return status; }
    public void setStatus(PaymentStatus status) { this.status = status; }
    public String getTask() { return task; }
    public String getReceiverUrl() { return receiverUrl; }
    public String getQuoteId() { return quoteId; }
    public void setQuoteId(String v) { this.quoteId = v; }
    public String getMerchantName() { return merchantName; }
    public void setMerchantName(String v) { this.merchantName = v; }
    public String getPayTo() { return payTo; }
    public void setPayTo(String v) { this.payTo = v; }
    public BigDecimal getAmountUsd() { return amountUsd; }
    public void setAmountUsd(BigDecimal v) { this.amountUsd = v; }
    public String getNetwork() { return network; }
    public void setNetwork(String v) { this.network = v; }
    public String getChainId() { return chainId; }
    public void setChainId(String v) { this.chainId = v; }
    public String getCoin() { return coin; }
    public void setCoin(String v) { this.coin = v; }
    public String getTokenAddress() { return tokenAddress; }
    public void setTokenAddress(String v) { this.tokenAddress = v; }
    public int getTokenDecimals() { return tokenDecimals; }
    public void setTokenDecimals(int v) { this.tokenDecimals = v; }
    public String getProtocol() { return protocol; }
    public void setProtocol(String v) { this.protocol = v; }
    public String getFlowId() { return flowId; }
    public void setFlowId(String v) { this.flowId = v; }
    public String getPaymentRequestId() { return paymentRequestId; }
    public void setPaymentRequestId(String v) { this.paymentRequestId = v; }
    public String getPaymentUrl() { return paymentUrl; }
    public void setPaymentUrl(String v) { this.paymentUrl = v; }
    public String getPayer() { return payer; }
    public void setPayer(String v) { this.payer = v; }
    public String getEip712Json() { return eip712Json; }
    public void setEip712Json(String v) { this.eip712Json = v; }
    public String getCartHash() { return cartHash; }
    public void setCartHash(String v) { this.cartHash = v; }
    public String getTokenTotalRaw() { return tokenTotalRaw; }
    public void setTokenTotalRaw(String v) { this.tokenTotalRaw = v; }
    public Instant getQuoteExpiresAt() { return quoteExpiresAt; }
    public void setQuoteExpiresAt(Instant v) { this.quoteExpiresAt = v; }
    public String getPaymentPayloadJson() { return paymentPayloadJson; }
    public void setPaymentPayloadJson(String v) { this.paymentPayloadJson = v; }
    public String getPaymentMandateContentsJson() { return paymentMandateContentsJson; }
    public void setPaymentMandateContentsJson(String v) { this.paymentMandateContentsJson = v; }
    public int getPrepareCount() { return prepareCount; }
    public void incPrepareCount() { this.prepareCount++; }
    public Instant getSignApprovedAt() { return signApprovedAt; }
    public void setSignApprovedAt(Instant v) { this.signApprovedAt = v; }
    public String getSignature() { return signature; }
    public void setSignature(String v) { this.signature = v; }
    public String getPaymentMandateJson() { return paymentMandateJson; }
    public void setPaymentMandateJson(String v) { this.paymentMandateJson = v; }
    public Instant getSubmitApprovedAt() { return submitApprovedAt; }
    public void setSubmitApprovedAt(Instant v) { this.submitApprovedAt = v; }
    public Instant getSubmitStartedAt() { return submitStartedAt; }
    public void setSubmitStartedAt(Instant v) { this.submitStartedAt = v; }
    public int getSubmitCalls() { return submitCalls; }
    public void incSubmitCalls() { this.submitCalls++; }
    public String getHspStatus() { return hspStatus; }
    public void setHspStatus(String v) { this.hspStatus = v; }
    public String getHspStatusReason() { return hspStatusReason; }
    public void setHspStatusReason(String v) { this.hspStatusReason = v; }
    public String getTxSignature() { return txSignature; }
    public void setTxSignature(String v) { this.txSignature = v; }
    public Boolean getAttributionVerified() { return attributionVerified; }
    public void setAttributionVerified(Boolean v) { this.attributionVerified = v; }
    public Instant getLastPolledAt() { return lastPolledAt; }
    public void setLastPolledAt(Instant v) { this.lastPolledAt = v; }
    public boolean isPendingReported() { return pendingReported; }
    public void setPendingReported(boolean v) { this.pendingReported = v; }
    public String getRegistryTxHash() { return registryTxHash; }
    public void setRegistryTxHash(String v) { this.registryTxHash = v; }
    public String getLastError() { return lastError; }
    public void setLastError(String v) { this.lastError = v; }
    public String getChaosCrashAt() { return chaosCrashAt; }
    public void setChaosCrashAt(String v) { this.chaosCrashAt = v; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant v) { this.updatedAt = v; }
}
