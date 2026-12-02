package io.livermore.hsp;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * The eight HSP Agentic Payment tools we use, one method per tool.
 * Values returned by one call are passed to the next unchanged.
 */
public interface HspGateway {

    String mode();

    ChainConfig getChainConfig();

    OrderCreated createOrder(String merchantName, String payTo, JsonNode cartMandate);

    Prepared preparePayment(String flowId, String payer, String protocol);

    /** Returns payment_mandate_json exactly as the gateway produced it. */
    JsonNode finalizePayment(String signature, JsonNode paymentPayload, JsonNode paymentMandateContents, String cartHash);

    SubmitResult submitPayment(JsonNode paymentMandateJson);

    QueryResult queryPayment(String flowId, String paymentRequestId, String expectedMerchantName);

    /** Live tool list with input schemas (mock returns its own description). */
    JsonNode describeTools();

    /** Implementation-specific counters for the admin page (e.g. the mock's duplicate-submit count). */
    default JsonNode diagnostics() {
        return null;
    }

    record OrderCreated(String flowId, String paymentRequestId, String paymentUrl, JsonNode raw) {}

    record Prepared(
            JsonNode eip712,
            String cartHash,
            String tokenTotalRaw,
            String quoteExpiresAt,
            String payTo,
            String payer,
            JsonNode paymentPayload,
            JsonNode paymentMandateContents,
            JsonNode raw) {}

    record SubmitResult(String status, JsonNode raw) {}

    /**
     * found=false means the gateway explicitly reports no submitted payment for this order.
     * An error is never mapped to found=false.
     */
    record QueryResult(
            boolean found,
            String status,
            String statusReason,
            String txSignature,
            Boolean attributionVerified,
            String network,
            JsonNode raw) {}
}
