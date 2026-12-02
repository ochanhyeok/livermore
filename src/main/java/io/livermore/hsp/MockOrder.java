package io.livermore.hsp;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;

/** Mock gateway state, persisted so the mock "gateway" survives our own crash like the real one would. */
@Entity
@Table(name = "mock_hsp_order")
public class MockOrder {

    @Id
    private String flowId;
    @Column(nullable = false, unique = true)
    private String paymentRequestId;
    private String merchantName;
    private String payTo;
    private String payer;
    private BigDecimal amountUsd;
    private String tokenTotalRaw;
    private String cartHash;
    @Lob
    private String eip712Json;
    private Instant quoteExpiresAt;
    private String status; // created | prepared | submitted
    private Instant submittedAt;
    private int submitCalls;
    private int prepareCalls;
    private Instant createdAt;

    protected MockOrder() {}

    public MockOrder(String flowId, String paymentRequestId, String merchantName, String payTo, BigDecimal amountUsd) {
        this.flowId = flowId;
        this.paymentRequestId = paymentRequestId;
        this.merchantName = merchantName;
        this.payTo = payTo;
        this.amountUsd = amountUsd;
        this.status = "created";
        this.createdAt = Instant.now();
    }

    public String getFlowId() { return flowId; }
    public String getPaymentRequestId() { return paymentRequestId; }
    public String getMerchantName() { return merchantName; }
    public String getPayTo() { return payTo; }
    public String getPayer() { return payer; }
    public void setPayer(String payer) { this.payer = payer; }
    public BigDecimal getAmountUsd() { return amountUsd; }
    public String getTokenTotalRaw() { return tokenTotalRaw; }
    public void setTokenTotalRaw(String v) { this.tokenTotalRaw = v; }
    public String getCartHash() { return cartHash; }
    public void setCartHash(String v) { this.cartHash = v; }
    public String getEip712Json() { return eip712Json; }
    public void setEip712Json(String v) { this.eip712Json = v; }
    public Instant getQuoteExpiresAt() { return quoteExpiresAt; }
    public void setQuoteExpiresAt(Instant v) { this.quoteExpiresAt = v; }
    public String getStatus() { return status; }
    public void setStatus(String v) { this.status = v; }
    public Instant getSubmittedAt() { return submittedAt; }
    public void setSubmittedAt(Instant v) { this.submittedAt = v; }
    public int getSubmitCalls() { return submitCalls; }
    public void incSubmitCalls() { this.submitCalls++; }
    public int getPrepareCalls() { return prepareCalls; }
    public void incPrepareCalls() { this.prepareCalls++; }
}
