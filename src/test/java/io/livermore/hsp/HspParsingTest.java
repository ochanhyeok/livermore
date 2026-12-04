package io.livermore.hsp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import io.livermore.config.Json;
import java.math.BigDecimal;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class HspParsingTest {

    @Test
    void chainConfig_findsTokensAndInheritsNetworkFromParent() {
        ChainConfig cfg = ChainConfig.parse(Json.parse("""
                {"networks":[
                  {"network":"ethereum-sepolia","chain_id":11155111,
                   "tokens":[{"coin":"USDC","address":"0xA","decimals":6,"payment_protocol":"eip3009"},
                             {"coin":"USDT","address":"0xB","decimals":6,"payment_protocol":"permit2"}]},
                  {"network":"hashkey-testnet","chain_id":133,
                   "tokens":[{"coin":"HSK","address":"0xC","decimals":18,"payment_protocol":"permit2"}]}]}
                """));

        assertThat(cfg.tokens()).hasSize(3);
        ChainConfig.TokenOption usdc = cfg.select("USDC");
        assertThat(usdc.network()).isEqualTo("ethereum-sepolia");
        assertThat(usdc.chainId()).isEqualTo("11155111");
        assertThat(usdc.protocol()).isEqualTo("eip3009");
        assertThat(cfg.select("HSK").decimals()).isEqualTo(18);
    }

    @Test
    void chainConfig_refusesToGuessBetweenSeveralTokensOfTheSameCoin() {
        ChainConfig cfg = ChainConfig.parse(Json.parse("""
                {"tokens":[{"coin":"USDC","address":"0xA","decimals":6,"network":"a"},
                           {"coin":"USDC","address":"0xB","decimals":6,"network":"b"}]}
                """));
        assertThatThrownBy(() -> cfg.select("USDC")).hasMessageContaining("Ambiguous");
    }

    @Test
    void chainConfig_liveShape_resolvesNetworkNameFromNetworksListAndSelectsByAddress() {
        // Shape returned by the live HSP QA get_chain_config on 2026-12-03 (trimmed).
        ChainConfig cfg = ChainConfig.parse(Json.parse("""
                {"networks":[{"chain_id":11155111,"name":"sepolia","is_testnet":true},
                             {"chain_id":133,"name":"hashkey-testnet","is_testnet":true}],
                 "tokens":[{"address":"0x1c7D4B196Cb0C7B01d743Fbc6116a902379C7238","chain_id":11155111,"decimals":6,
                            "symbol":"USDC","payment_protocol":"eip3009"},
                           {"address":"0x56dc763551F106c9EA80CCA0521f7a7Bca79eC9E","chain_id":11155111,"decimals":6,
                            "symbol":"USDC1","payment_protocol":"eip3009"},
                           {"address":"0x8FE3cB719Ee4410E236Cd6b72ab1fCDC06eF53c6","chain_id":133,"decimals":6,
                            "symbol":"USDC","payment_protocol":"eip3009"}]}
                """));

        assertThatThrownBy(() -> cfg.select("USDC")).hasMessageContaining("Ambiguous");
        ChainConfig.TokenOption t = cfg.select("0x1c7d4b196cb0c7b01d743fbc6116a902379c7238", "USDC");
        assertThat(t.network()).isEqualTo("sepolia");
        assertThat(t.chainId()).isEqualTo("11155111");
        assertThat(t.coin()).isEqualTo("USDC");
        assertThat(t.protocol()).isEqualTo("eip3009");
        assertThatThrownBy(() -> cfg.select("0x0000000000000000000000000000000000000001", "USDC"))
                .hasMessageContaining("no enabled token");
    }

    @Test
    void cartMandate_hasEveryFieldTheGuideRequires() {
        ChainConfig.TokenOption token = new ChainConfig.TokenOption("ethereum-sepolia", "11155111", "USDC", "0xA", 6, "eip3009");
        JsonNode cart = CartMandateBuilder.build("cart-1", "task", new BigDecimal("0.10"),
                "0x1111111111111111111111111111111111111111", token, Instant.parse("2026-12-02T12:00:00Z"));

        JsonNode c = cart.path("contents");
        assertThat(c.path("id").asText()).isEqualTo("cart-1");
        assertThat(Instant.parse(c.path("cart_expiry").asText())).isEqualTo(Instant.parse("2026-12-02T14:00:00Z"));
        JsonNode method = c.path("payment_request").path("method_data").get(0);
        assertThat(method.path("supported_methods").asText()).isEqualTo("https://www.x402.org/");
        assertThat(method.path("data").path("x402Version").asInt()).isEqualTo(2);
        assertThat(method.path("data").path("network").asText()).isEqualTo("ethereum-sepolia");
        JsonNode totalAmount = c.path("payment_request").path("details").path("total").path("amount");
        assertThat(totalAmount.path("currency").asText()).isEqualTo("USD");
        assertThat(totalAmount.path("value").isTextual()).isTrue(); // live gateway: 400 for a JSON number
        assertThat(totalAmount.path("value").asText()).isEqualTo("0.10");
        assertThat(cart.has("merchant_authorization")).isFalse();
    }

    @Test
    void queryResult_readsNestedPaymentFields() {
        HspGateway.QueryResult q = HspResponses.query(Json.parse("""
                {"status":"payment-finalized","attribution_verified":true,
                 "payment":{"tx_signature":"0xabc","network":"ethereum-sepolia","status_reason":null}}
                """));
        assertThat(q.found()).isTrue();
        assertThat(q.status()).isEqualTo("payment-finalized");
        assertThat(q.txSignature()).isEqualTo("0xabc");
        assertThat(q.attributionVerified()).isTrue();
    }

    @Test
    void prepared_failsLoudlyWhenARequiredFieldIsMissing() {
        assertThatThrownBy(() -> HspResponses.prepared(Json.parse("{\"eip712\":{},\"cart_hash\":\"x\"}")))
                .isInstanceOf(HspException.class)
                .hasMessageContaining("token_total_raw");
    }

    @Test
    void toolError_extractsGatewayCode() {
        HspException e = HspException.fromToolError("submit_payment: Gateway error 30043 quote expired");
        assertThat(e.code()).isEqualTo("30043");
        assertThat(e.isQuoteExpired()).isTrue();
        assertThat(e.uncertain()).isFalse();
    }
}
