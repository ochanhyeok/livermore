package io.livermore.hsp;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.livermore.config.Json;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

/**
 * Builds the cart_mandate for create_order with the fields the HSP guide requires:
 * contents.id, contents.cart_expiry (RFC3339), contents.payment_request.method_data[]
 * (supported_methods = https://www.x402.org/, data.x402Version = 2, network/token values from
 * get_chain_config) and contents.payment_request.details (amount.currency = USD).
 * No merchant_authorization. Re-check the exact field names against the live create_order schema.
 */
public final class CartMandateBuilder {

    public static final String X402 = "https://www.x402.org/";
    private static final Duration CART_TTL = Duration.ofHours(2);

    private CartMandateBuilder() {}

    public static ObjectNode build(String cartId, String label, BigDecimal amountUsd, String payTo,
                                   ChainConfig.TokenOption token, Instant now) {
        ObjectNode root = Json.obj();
        ObjectNode contents = root.putObject("contents");
        contents.put("id", cartId);
        contents.put("cart_expiry", now.plus(CART_TTL).truncatedTo(ChronoUnit.SECONDS).toString());

        ObjectNode request = contents.putObject("payment_request");
        ArrayNode methods = request.putArray("method_data");
        ObjectNode method = methods.addObject();
        method.put("supported_methods", X402);
        ObjectNode data = method.putObject("data");
        data.put("x402Version", 2);
        data.put("network", token.network());
        if (token.chainId() != null) {
            data.put("chain_id", Long.parseLong(token.chainId()));
        }
        data.put("contract_address", token.address());
        data.put("coin", token.coin());
        data.put("pay_to", payTo); // the server overrides this with the separately supplied pay_to

        ObjectNode details = request.putObject("details");
        details.put("id", cartId);
        ArrayNode items = details.putArray("display_items");
        ObjectNode item = items.addObject();
        item.put("label", label);
        amount(item.putObject("amount"), amountUsd);
        ObjectNode total = details.putObject("total");
        total.put("label", "Total");
        amount(total.putObject("amount"), amountUsd);
        return root;
    }

    private static void amount(ObjectNode node, BigDecimal usd) {
        node.put("currency", "USD");
        // Live gateway rejects a JSON number here (400 code 10001); it must be a decimal string.
        node.put("value", usd.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString());
    }
}
