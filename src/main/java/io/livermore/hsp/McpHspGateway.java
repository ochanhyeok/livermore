package io.livermore.hsp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.livermore.config.Json;
import io.livermore.config.LivermoreProperties;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Real HSP Agentic Payment gateway over MCP. Connects lazily (never on startup) so a blocked
 * endpoint is not hit repeatedly.
 *
 * Argument names checked against the live tools/list schemas on 2026-12-03.
 */
@Component
@ConditionalOnProperty(name = "livermore.hsp.mode", havingValue = "mcp")
public class McpHspGateway implements HspGateway {

    private static final Logger log = LoggerFactory.getLogger(McpHspGateway.class);
    public static final List<String> REQUIRED_TOOLS = List.of(
            "get_chain_config", "create_order", "get_order", "prepare_payment",
            "finalize_payment", "estimate_fee", "submit_payment", "query_payment");

    private final McpClient mcp;

    public McpHspGateway(LivermoreProperties props) {
        this.mcp = new McpClient(props.hsp().mcpUrl(), props.hsp().requestTimeout());
        log.info("HSP mode=mcp endpoint={}", props.hsp().mcpUrl());
    }

    @Override
    public String mode() {
        return "mcp";
    }

    @Override
    public ChainConfig getChainConfig() {
        return ChainConfig.parse(mcp.callTool("get_chain_config", Json.obj()));
    }

    @Override
    public OrderCreated createOrder(String merchantName, String payTo, JsonNode cartMandate) {
        ObjectNode args = Json.obj();
        args.put("merchant_name", merchantName);
        args.put("pay_to", payTo);
        args.set("cart_mandate", cartMandate);
        return HspResponses.order(mcp.callTool("create_order", args));
    }

    @Override
    public Prepared preparePayment(String flowId, String payer, String protocol) {
        ObjectNode args = Json.obj();
        args.put("flow_id", flowId);
        args.put("payer", payer);
        args.put("protocol", protocol);
        return HspResponses.prepared(mcp.callTool("prepare_payment", args));
    }

    @Override
    public JsonNode finalizePayment(String signature, JsonNode paymentPayload, JsonNode paymentMandateContents, String cartHash) {
        ObjectNode args = Json.obj();
        args.put("signature", signature);
        args.set("payment_payload", paymentPayload);
        args.set("payment_mandate_contents", paymentMandateContents);
        args.put("cart_hash", cartHash);
        JsonNode r = mcp.callTool("finalize_payment", args);
        JsonNode mandate = r.get("payment_mandate_json");
        if (mandate == null || mandate.isNull()) {
            throw new HspException("BAD_RESPONSE", "finalize_payment returned no payment_mandate_json: " + r, false);
        }
        return mandate;
    }

    @Override
    public SubmitResult submitPayment(JsonNode paymentMandateJson) {
        ObjectNode args = Json.obj();
        // Live schema: payment_mandate_json is a string. Pass finalize_payment's value unchanged.
        args.put("payment_mandate_json", paymentMandateJson.isTextual()
                ? paymentMandateJson.textValue() : Json.write(paymentMandateJson));
        JsonNode r = mcp.callTool("submit_payment", args);
        return new SubmitResult(Json.firstText(r, "status", "payment.status"), r);
    }

    @Override
    public QueryResult queryPayment(String flowId, String paymentRequestId, String expectedMerchantName) {
        ObjectNode args = Json.obj();
        if (flowId != null) {
            args.put("flow_id", flowId);
        } else {
            args.put("payment_request_id", paymentRequestId);
        }
        args.put("expected_merchant_name", expectedMerchantName);
        return HspResponses.query(mcp.callTool("query_payment", args));
    }

    @Override
    public JsonNode describeTools() {
        JsonNode tools = mcp.listTools();
        ObjectNode out = Json.obj();
        out.set("tools", tools.path("tools"));
        var present = new java.util.ArrayList<String>();
        tools.path("tools").forEach(t -> present.add(t.path("name").asText()));
        var missing = REQUIRED_TOOLS.stream().filter(n -> !present.contains(n)).toList();
        out.set("missing_required_tools", Json.M.valueToTree(missing));
        return out;
    }
}
