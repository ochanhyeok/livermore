package io.livermore.config;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Jackson 2 helper for HSP payloads. HSP values are stored and forwarded as raw JSON so they
 * reach the next tool call unchanged (the guide forbids rebuilding or re-typing them).
 */
public final class Json {

    public static final ObjectMapper M = new ObjectMapper();

    private Json() {}

    public static JsonNode parse(String json) {
        if (json == null) {
            return null;
        }
        try {
            return M.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("invalid JSON", e);
        }
    }

    public static String write(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return M.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    public static ObjectNode obj() {
        return M.createObjectNode();
    }

    /** Converts to plain Maps/Lists so Spring MVC's own JSON stack can render it. */
    public static Object plain(String json) {
        if (json == null) {
            return null;
        }
        return M.convertValue(parse(json), Object.class);
    }

    public static Object plain(JsonNode node) {
        return node == null ? null : M.convertValue(node, Object.class);
    }

    /** Scalar field as text; null when absent, null or a container. */
    public static String text(JsonNode node, String field) {
        if (node == null) {
            return null;
        }
        JsonNode v = node.get(field);
        if (v == null || v.isNull() || v.isContainerNode()) {
            return null;
        }
        return v.asText();
    }

    public static String firstText(JsonNode node, String... paths) {
        for (String path : paths) {
            JsonNode cur = node;
            String[] parts = path.split("\\.");
            for (int i = 0; i < parts.length - 1 && cur != null; i++) {
                cur = cur.get(parts[i]);
            }
            String v = text(cur, parts[parts.length - 1]);
            if (v != null && !v.isEmpty()) {
                return v;
            }
        }
        return null;
    }
}
