package io.livermore.hsp;

import com.fasterxml.jackson.databind.JsonNode;
import io.livermore.config.Json;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Parsed get_chain_config response. The parser walks the tree for token entries
 * (objects with an address plus decimals or payment_protocol) and inherits network and
 * chain_id from the enclosing object, so it does not depend on one exact nesting.
 */
public record ChainConfig(JsonNode raw, List<TokenOption> tokens) {

    public record TokenOption(
            String network, String chainId, String coin, String address, int decimals, String protocol) {}

    public static ChainConfig parse(JsonNode raw) {
        List<TokenOption> found = new ArrayList<>();
        walk(raw, null, null, found);
        // Live HSP shape: tokens carry only chain_id; network names sit in a separate networks[] list.
        Map<String, String> names = new HashMap<>();
        raw.path("networks").forEach(n -> {
            String cid = Json.text(n, "chain_id");
            String name = Json.text(n, "name");
            if (cid != null && name != null) {
                names.put(cid, name);
            }
        });
        List<TokenOption> out = found.stream()
                .map(t -> t.network() != null || t.chainId() == null ? t
                        : new TokenOption(names.get(t.chainId()), t.chainId(), t.coin(), t.address(), t.decimals(), t.protocol()))
                .toList();
        return new ChainConfig(raw, out);
    }

    private static void walk(JsonNode node, String network, String chainId, List<TokenOption> out) {
        if (node == null) {
            return;
        }
        if (node.isArray()) {
            node.forEach(child -> walk(child, network, chainId, out));
            return;
        }
        if (!node.isObject()) {
            return;
        }
        String net = firstNonNull(Json.text(node, "network"), Json.text(node, "network_name"), network);
        String cid = firstNonNull(Json.text(node, "chain_id"), Json.text(node, "chainId"), chainId);
        String address = firstNonNull(Json.text(node, "address"), Json.text(node, "contract_address"));
        if (address != null && (node.has("decimals") || node.has("payment_protocol"))) {
            out.add(new TokenOption(
                    net,
                    cid,
                    firstNonNull(Json.text(node, "coin"), Json.text(node, "symbol"), Json.text(node, "name")),
                    address,
                    node.path("decimals").asInt(6),
                    Json.text(node, "payment_protocol")));
        }
        node.fields().forEachRemaining(e -> {
            if (e.getValue().isContainerNode()) {
                walk(e.getValue(), net, cid, out);
            }
        });
    }

    /** Picks the token at the preferred contract address; falls back to the coin symbol. */
    public TokenOption select(String preferredAddress, String preferredCoin) {
        if (preferredAddress != null && !preferredAddress.isBlank()) {
            return tokens.stream()
                    .filter(t -> preferredAddress.equalsIgnoreCase(t.address()))
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException("get_chain_config has no enabled token at "
                            + preferredAddress + ". Options: " + tokens));
        }
        return select(preferredCoin);
    }

    /** Picks the preferred coin when present; refuses to guess between several otherwise. */
    public TokenOption select(String preferredCoin) {
        if (tokens.isEmpty()) {
            throw new IllegalStateException("get_chain_config returned no token entries: " + raw);
        }
        List<TokenOption> matches = tokens.stream()
                .filter(t -> preferredCoin != null && preferredCoin.equalsIgnoreCase(t.coin()))
                .toList();
        if (matches.size() == 1) {
            return matches.get(0);
        }
        if (matches.isEmpty() && tokens.size() == 1) {
            return tokens.get(0);
        }
        throw new IllegalStateException("Ambiguous token choice for coin=" + preferredCoin
                + "; set livermore.hsp.preferred-coin. Options: " + tokens);
    }

    @SafeVarargs
    private static <T> T firstNonNull(T... values) {
        for (T v : values) {
            if (v != null) {
                return v;
            }
        }
        return null;
    }
}
