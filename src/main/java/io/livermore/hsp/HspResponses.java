package io.livermore.hsp;

import com.fasterxml.jackson.databind.JsonNode;
import io.livermore.config.Json;

/** Maps raw tool results into the gateway records. Shared by the MCP and mock gateways. */
final class HspResponses {

    private HspResponses() {}

    static HspGateway.OrderCreated order(JsonNode r) {
        return new HspGateway.OrderCreated(
                require(r, Json.firstText(r, "flow_id", "data.flow_id", "order.flow_id"), "flow_id"),
                require(r, Json.firstText(r, "payment_request_id", "data.payment_request_id", "order.payment_request_id"),
                        "payment_request_id"),
                Json.firstText(r, "payment_url", "data.payment_url", "order.payment_url"),
                r);
    }

    static HspGateway.Prepared prepared(JsonNode r) {
        JsonNode eip712 = r.get("eip712");
        if (eip712 == null || !eip712.isObject()) {
            throw new HspException("BAD_RESPONSE", "prepare_payment returned no eip712 object: " + r, false);
        }
        return new HspGateway.Prepared(
                eip712,
                require(r, Json.text(r, "cart_hash"), "cart_hash"),
                require(r, Json.text(r, "token_total_raw"), "token_total_raw"),
                require(r, Json.text(r, "quote_expires_at"), "quote_expires_at"),
                Json.text(r, "pay_to"),
                Json.text(r, "payer"),
                r.get("payment_payload"),
                r.get("payment_mandate_contents"),
                r);
    }

    static HspGateway.QueryResult query(JsonNode r) {
        String status = Json.firstText(r, "status", "payment.status");
        JsonNode attr = r.has("attribution_verified") ? r.get("attribution_verified")
                : r.path("payment").get("attribution_verified");
        return new HspGateway.QueryResult(
                status != null,
                status,
                Json.firstText(r, "payment.status_reason", "status_reason"),
                Json.firstText(r, "payment.tx_signature", "tx_signature"),
                attr == null || attr.isNull() ? null : attr.asBoolean(),
                Json.firstText(r, "payment.network", "network"),
                r);
    }

    private static String require(JsonNode raw, String value, String field) {
        if (value == null || value.isEmpty()) {
            throw new HspException("BAD_RESPONSE", "missing " + field + " in response: " + raw, false);
        }
        return value;
    }
}
