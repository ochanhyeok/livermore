package io.livermore.hsp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.livermore.config.Json;
import io.livermore.config.LivermoreProperties;
import io.livermore.wallet.PayerWallet;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Offline stand-in for HSP with the same call shapes. It moves no funds and never invents a
 * transaction hash (tx_signature stays empty). It does verify that the EIP-712 signature
 * recovers to the payer, and it counts submit_payment calls per order so duplicate submissions
 * are visible.
 */
@Component
@ConditionalOnProperty(name = "livermore.hsp.mode", havingValue = "mock", matchIfMissing = true)
public class MockHspGateway implements HspGateway {

    private static final Logger log = LoggerFactory.getLogger(MockHspGateway.class);
    static final String NETWORK = "ethereum-sepolia";
    static final long CHAIN_ID = 11155111L;
    static final String USDC = "0x1c7D4B196Cb0C7B01d743Fbc6116a902379C7238";
    private static final SecureRandom RANDOM = new SecureRandom();

    private final MockOrderRepository orders;
    private final Duration quoteTtl;
    private final Duration submitLatency;
    private final Clock clock;

    public MockHspGateway(MockOrderRepository orders, LivermoreProperties props, Clock clock) {
        this.orders = orders;
        this.clock = clock;
        this.quoteTtl = props.hsp().mockQuoteTtl();
        this.submitLatency = props.hsp().mockSubmitLatency();
        log.warn("HSP mode=mock: no funds move, no real tx hashes. Set HSP_MODE=mcp for the real gateway.");
    }

    @Override
    public String mode() {
        return "mock";
    }

    @Override
    public ChainConfig getChainConfig() {
        ObjectNode root = Json.obj();
        root.put("mock", true);
        ArrayNode networks = root.putArray("networks");
        ObjectNode net = networks.addObject();
        net.put("network", NETWORK);
        net.put("chain_id", CHAIN_ID);
        ObjectNode token = net.putArray("tokens").addObject();
        token.put("coin", "USDC");
        token.put("address", USDC);
        token.put("decimals", 6);
        token.put("payment_protocol", "eip3009");
        return ChainConfig.parse(root);
    }

    @Override
    public synchronized OrderCreated createOrder(String merchantName, String payTo, JsonNode cartMandate) {
        BigDecimal usd = new BigDecimal(cartMandate.path("contents").path("payment_request")
                .path("details").path("total").path("amount").path("value").asText("0"));
        String flowId = "mock_flow_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String prId = "mock_pr_" + UUID.randomUUID();
        orders.save(new MockOrder(flowId, prId, merchantName, payTo, usd));
        ObjectNode raw = Json.obj();
        raw.put("flow_id", flowId);
        raw.put("payment_request_id", prId);
        raw.put("payment_url", "https://mock.invalid/pay/" + flowId);
        return HspResponses.order(raw);
    }

    @Override
    public synchronized Prepared preparePayment(String flowId, String payer, String protocol) {
        MockOrder o = find(flowId);
        if ("submitted".equals(o.getStatus())) {
            throw new HspException("MOCK_ALREADY_SUBMITTED", "payment already submitted for " + flowId, false);
        }
        String raw = o.getAmountUsd().movePointRight(6).toBigInteger().toString();
        Instant expires = clock.instant().plus(quoteTtl).truncatedTo(ChronoUnit.SECONDS);
        ObjectNode eip712 = transferWithAuthorization(payer, o.getPayTo(), raw, expires);
        String cartHash = randomHex(32);

        o.setPayer(payer);
        o.setTokenTotalRaw(raw);
        o.setCartHash(cartHash);
        o.setEip712Json(Json.write(eip712));
        o.setQuoteExpiresAt(expires);
        o.setStatus("prepared");
        o.incPrepareCalls();
        orders.save(o);

        ObjectNode r = Json.obj();
        r.set("eip712", eip712);
        r.put("cart_hash", cartHash);
        r.put("token_total_raw", raw);
        r.put("quote_expires_at", expires.toString());
        r.put("pay_to", o.getPayTo());
        r.put("payer", payer);
        r.put("payment_request_id", o.getPaymentRequestId());
        r.put("gas_fee_advanced", true);
        ObjectNode payload = r.putObject("payment_payload");
        payload.put("x402Version", 2);
        payload.putObject("payload").put("signature", "");
        ObjectNode contents = r.putObject("payment_mandate_contents");
        contents.put("payment_mandate_id", o.getPaymentRequestId());
        contents.put("flow_id", flowId);
        return HspResponses.prepared(r);
    }

    @Override
    public synchronized JsonNode finalizePayment(String signature, JsonNode paymentPayload, JsonNode contents, String cartHash) {
        MockOrder o = orders.findByCartHash(cartHash)
                .orElseThrow(() -> new HspException("MOCK_NOT_FOUND", "unknown cart_hash", false));
        if (clock.instant().isAfter(o.getQuoteExpiresAt())) {
            throw new HspException(HspException.QUOTE_EXPIRED, "30043 quote expired", false);
        }
        String signer = PayerWallet.recover(Json.parse(o.getEip712Json()), signature);
        if (!signer.equalsIgnoreCase(o.getPayer())) {
            throw new HspException("MOCK_BAD_SIGNATURE", "signature recovers to " + signer + ", expected " + o.getPayer(), false);
        }
        ObjectNode mandate = Json.obj();
        mandate.put("mock", true);
        mandate.put("flow_id", o.getFlowId());
        mandate.put("cart_hash", cartHash);
        mandate.put("signature", signature);
        return mandate;
    }

    @Override
    public SubmitResult submitPayment(JsonNode mandate) {
        String status;
        synchronized (this) {
            MockOrder o = find(mandate.path("flow_id").asText());
            if (!cartHashMatches(o, mandate)) {
                throw new HspException(HspException.QUOTE_EXPIRED, "30043 mandate is for an old quote", false);
            }
            o.incSubmitCalls();
            if ("submitted".equals(o.getStatus())) {
                log.error("MOCK GATEWAY: DUPLICATE submit_payment for flow {} (call #{})", o.getFlowId(), o.getSubmitCalls());
            } else {
                if (clock.instant().isAfter(o.getQuoteExpiresAt())) {
                    orders.save(o);
                    throw new HspException(HspException.QUOTE_EXPIRED, "30043 quote expired", false);
                }
                o.setStatus("submitted");
                o.setSubmittedAt(clock.instant());
            }
            orders.save(o);
            status = "payment-submitted";
        }
        // Accepted by the "gateway" but the response is slow: the window where a crash leaves us unsure.
        sleep(submitLatency);
        ObjectNode raw = Json.obj();
        raw.put("status", status);
        return new SubmitResult(status, raw);
    }

    @Override
    public QueryResult queryPayment(String flowId, String paymentRequestId, String expectedMerchantName) {
        MockOrder o = find(flowId);
        ObjectNode r = Json.obj();
        if (!"submitted".equals(o.getStatus())) {
            r.put("order_status", o.getStatus());
            return new QueryResult(false, null, null, null, null, NETWORK, r);
        }
        long s = Duration.between(o.getSubmittedAt(), clock.instant()).toSeconds();
        String status = s < 4 ? "payment-submitted" : s < 8 ? "payment-verified" : s < 12 ? "payment-processing"
                : s < 16 ? "payment-included" : s < 22 ? "payment-safe" : "payment-finalized";
        r.put("status", status);
        r.put("attribution_verified", o.getMerchantName().equals(expectedMerchantName));
        ObjectNode p = r.putObject("payment");
        p.put("status", status);
        p.put("network", NETWORK);
        p.put("to_pay_address", o.getPayTo());
        p.put("payer_address", o.getPayer());
        p.put("tx_signature", ""); // mock: there is no on-chain transaction
        return HspResponses.query(r);
    }

    @Override
    public JsonNode describeTools() {
        ObjectNode r = Json.obj();
        r.put("mode", "mock");
        r.set("tools", Json.M.valueToTree(McpHspGateway.REQUIRED_TOOLS));
        return r;
    }

    @Override
    public ObjectNode diagnostics() {
        ObjectNode r = Json.obj();
        r.put("orders", orders.count());
        r.put("submit_payment_calls", orders.totalSubmitCalls());
        r.put("orders_with_duplicate_submit", orders.ordersWithDuplicateSubmits());
        return r;
    }

    private boolean cartHashMatches(MockOrder o, JsonNode mandate) {
        return o.getCartHash() != null && o.getCartHash().equals(mandate.path("cart_hash").asText());
    }

    private MockOrder find(String flowId) {
        return orders.findById(flowId)
                .orElseThrow(() -> new HspException("MOCK_NOT_FOUND", "order not found: " + flowId, false));
    }

    private static ObjectNode transferWithAuthorization(String from, String to, String value, Instant validBefore) {
        ObjectNode td = Json.obj();
        ObjectNode types = td.putObject("types");
        ArrayNode domainType = types.putArray("EIP712Domain");
        field(domainType, "name", "string");
        field(domainType, "version", "string");
        field(domainType, "chainId", "uint256");
        field(domainType, "verifyingContract", "address");
        ArrayNode twa = types.putArray("TransferWithAuthorization");
        field(twa, "from", "address");
        field(twa, "to", "address");
        field(twa, "value", "uint256");
        field(twa, "validAfter", "uint256");
        field(twa, "validBefore", "uint256");
        field(twa, "nonce", "bytes32");
        td.put("primaryType", "TransferWithAuthorization");
        ObjectNode domain = td.putObject("domain");
        domain.put("name", "USDC");
        domain.put("version", "2");
        domain.put("chainId", CHAIN_ID);
        domain.put("verifyingContract", USDC);
        ObjectNode msg = td.putObject("message");
        msg.put("from", from);
        msg.put("to", to);
        msg.put("value", value);
        msg.put("validAfter", "0");
        msg.put("validBefore", BigInteger.valueOf(validBefore.getEpochSecond()).toString());
        msg.put("nonce", "0x" + randomHex(32));
        return td;
    }

    private static void field(ArrayNode arr, String name, String type) {
        ObjectNode f = arr.addObject();
        f.put("name", name);
        f.put("type", type);
    }

    private static String randomHex(int bytes) {
        byte[] b = new byte[bytes];
        RANDOM.nextBytes(b);
        return HexFormat.of().formatHex(b);
    }

    private static void sleep(Duration d) {
        try {
            Thread.sleep(d.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
