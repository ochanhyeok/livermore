package io.livermore.payment;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** API representation. Never includes the signature, the mandate JWT or any key material. */
public record PaymentView(
        String id,
        String idempotencyKey,
        PaymentStatus status,
        String hspStatus,
        String task,
        String merchantName,
        String payTo,
        String payer,
        BigDecimal amountUsd,
        String network,
        String coin,
        String tokenAddress,
        String protocol,
        String flowId,
        String paymentRequestId,
        String tokenTotalRaw,
        String tokenAmount,
        Instant quoteExpiresAt,
        int quotesIssued,
        int submitCalls,
        Boolean attributionVerified,
        String txSignature,
        String hspStatusReason,
        String registryTxHash,
        String lastError,
        Map<String, Object> nextAction,
        Instant createdAt,
        Instant updatedAt,
        List<Event> events) {

    public record Event(Instant at, PaymentStatus from, PaymentStatus to, String note) {}

    static PaymentView of(Payment p, List<PaymentEvent> events) {
        return new PaymentView(
                p.getId(), p.getIdempotencyKey(), p.getStatus(), p.getHspStatus(), p.getTask(), p.getMerchantName(),
                p.getPayTo(), p.getPayer(), p.getAmountUsd(), p.getNetwork(), p.getCoin(), p.getTokenAddress(),
                p.getProtocol(), p.getFlowId(), p.getPaymentRequestId(), p.getTokenTotalRaw(), tokenAmount(p),
                p.getQuoteExpiresAt(), p.getPrepareCount(), p.getSubmitCalls(), p.getAttributionVerified(),
                emptyToNull(p.getTxSignature()), p.getHspStatusReason(), p.getRegistryTxHash(), p.getLastError(),
                nextAction(p), p.getCreatedAt(), p.getUpdatedAt(),
                events == null ? null : events.stream().map(e -> new Event(e.getAt(), e.getFromStatus(), e.getToStatus(), e.getNote())).toList());
    }

    private static Map<String, Object> nextAction(Payment p) {
        String path = switch (p.getStatus()) {
            case AWAITING_SIGN_APPROVAL -> "/payments/" + p.getId() + "/approve-sign";
            case AWAITING_SUBMIT_APPROVAL -> "/payments/" + p.getId() + "/approve-submit";
            default -> null;
        };
        if (path == null) {
            return null;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("review", Map.of(
                "pay_to", p.getPayTo(),
                "payer", p.getPayer(),
                "token_total_raw", p.getTokenTotalRaw(),
                "token_amount", tokenAmount(p) + " " + p.getCoin(),
                "quote_expires_at", String.valueOf(p.getQuoteExpiresAt())));
        m.put("approve", "POST " + path);
        m.put("body", Map.of("tokenTotalRaw", p.getTokenTotalRaw()));
        return m;
    }

    private static String tokenAmount(Payment p) {
        if (p.getTokenTotalRaw() == null) {
            return null;
        }
        return new BigDecimal(new BigInteger(p.getTokenTotalRaw())).movePointLeft(p.getTokenDecimals()).toPlainString();
    }

    private static String emptyToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }
}
