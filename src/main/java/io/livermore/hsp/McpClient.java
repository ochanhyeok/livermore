package io.livermore.hsp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import io.livermore.config.Json;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Minimal MCP client over Streamable HTTP: initialize, keep Mcp-Session-Id, tools/list, tools/call.
 * Handles both JSON and SSE (text/event-stream) responses.
 */
public class McpClient {

    private static final Logger log = LoggerFactory.getLogger(McpClient.class);
    private static final String PROTOCOL_VERSION = "2025-06-18";

    private final HttpClient http;
    private final URI endpoint;
    private final Duration timeout;
    private final AtomicLong ids = new AtomicLong(1);
    private volatile String sessionId;
    private volatile boolean initialized;

    public McpClient(String url, Duration timeout) {
        this.endpoint = URI.create(url);
        this.timeout = timeout;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    }

    public JsonNode listTools() {
        ensureInitialized();
        return request("tools/list", Json.obj(), true);
    }

    /** Calls a tool and returns its payload (structuredContent, else JSON parsed from the text content). */
    public JsonNode callTool(String name, ObjectNode arguments) {
        ensureInitialized();
        ObjectNode params = Json.obj();
        params.put("name", name);
        params.set("arguments", arguments);
        JsonNode result = request("tools/call", params, true);
        String text = firstText(result);
        if (result.path("isError").asBoolean(false)) {
            throw HspException.fromToolError(name + ": " + (text != null ? text : result.toString()));
        }
        JsonNode structured = result.get("structuredContent");
        if (structured != null && !structured.isNull()) {
            return structured;
        }
        if (text == null) {
            return result;
        }
        try {
            return Json.M.readTree(text);
        } catch (IOException e) {
            return TextNode.valueOf(text);
        }
    }

    private synchronized void ensureInitialized() {
        if (initialized) {
            return;
        }
        ObjectNode params = Json.obj();
        params.put("protocolVersion", PROTOCOL_VERSION);
        params.set("capabilities", Json.obj());
        ObjectNode info = params.putObject("clientInfo");
        info.put("name", "livermore-payer-agent");
        info.put("version", "0.1.0");
        JsonNode result = send("initialize", params, false);
        log.info("MCP initialized: server={} session={}", result.path("serverInfo"), sessionId != null);
        notifyInitialized();
        initialized = true;
    }

    private JsonNode request(String method, ObjectNode params, boolean retryOnExpiredSession) {
        try {
            return send(method, params, true);
        } catch (SessionExpired e) {
            if (!retryOnExpiredSession) {
                throw new HspException("SESSION", "MCP session expired", false);
            }
            synchronized (this) {
                initialized = false;
                sessionId = null;
            }
            ensureInitialized();
            return request(method, params, false);
        }
    }

    private JsonNode send(String method, ObjectNode params, boolean withSession) {
        long id = ids.getAndIncrement();
        ObjectNode body = Json.obj();
        body.put("jsonrpc", "2.0");
        body.put("id", id);
        body.put("method", method);
        body.set("params", params);
        HttpResponse<String> resp = post(body, withSession);
        if (resp.statusCode() == 404 && withSession && sessionId != null) {
            throw new SessionExpired();
        }
        if (resp.statusCode() == 403) {
            throw new HspException("BLOCKED", "HTTP 403 from HSP MCP (IP not allowlisted?). Do not retry repeatedly.", false);
        }
        if (resp.statusCode() >= 400) {
            throw new HspException("HTTP_" + resp.statusCode(), method + " failed: HTTP " + resp.statusCode() + " " + abbreviate(resp.body()), false);
        }
        resp.headers().firstValue("Mcp-Session-Id").ifPresent(s -> sessionId = s);
        JsonNode msg = extractMessage(resp, id);
        if (msg.has("error")) {
            JsonNode err = msg.get("error");
            throw HspException.fromToolError(method + ": " + err.path("code").asText() + " " + err.path("message").asText()
                    + (err.has("data") ? " " + err.get("data") : ""));
        }
        return msg.path("result");
    }

    private void notifyInitialized() {
        ObjectNode body = Json.obj();
        body.put("jsonrpc", "2.0");
        body.put("method", "notifications/initialized");
        post(body, true);
    }

    private HttpResponse<String> post(ObjectNode body, boolean withSession) {
        HttpRequest.Builder b = HttpRequest.newBuilder(endpoint)
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(Json.write(body)));
        if (withSession && sessionId != null) {
            b.header("Mcp-Session-Id", sessionId);
        }
        if (initialized) {
            b.header("MCP-Protocol-Version", PROTOCOL_VERSION);
        }
        try {
            return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        } catch (HttpTimeoutException e) {
            throw new HspException("TIMEOUT", "HSP MCP request timed out; outcome unknown", true, e);
        } catch (IOException e) {
            throw new HspException("IO", "HSP MCP connection error; outcome unknown: " + e.getMessage(), true, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new HspException("INTERRUPTED", "interrupted; outcome unknown", true, e);
        }
    }

    private JsonNode extractMessage(HttpResponse<String> resp, long id) {
        String contentType = resp.headers().firstValue("Content-Type").orElse("");
        String body = resp.body() == null ? "" : resp.body();
        if (!contentType.contains("text/event-stream")) {
            return Json.parse(body);
        }
        return parseSse(body, id);
    }

    static JsonNode parseSse(String body, long id) {
        JsonNode last = null;
        StringBuilder data = new StringBuilder();
        // limit -1 keeps trailing empty lines: the blank line that ends the last SSE event.
        for (String line : (body + "\n\n").split("\r?\n", -1)) {
            String l = line.stripTrailing();
            if (l.startsWith("data:")) {
                data.append(l.substring(5).trim());
            } else if (l.isEmpty() && !data.isEmpty()) {
                JsonNode node = Json.parse(data.toString());
                data.setLength(0);
                if (node.path("id").asLong(-1) == id) {
                    return node;
                }
                last = node;
            }
        }
        if (last == null) {
            throw new HspException("BAD_RESPONSE", "empty SSE response", false);
        }
        return last;
    }

    private static String abbreviate(String s) {
        if (s == null) {
            return "";
        }
        return s.length() > 300 ? s.substring(0, 300) + "..." : s;
    }

    private static String firstText(JsonNode result) {
        for (JsonNode c : result.path("content")) {
            if ("text".equals(c.path("type").asText())) {
                return c.path("text").asText();
            }
        }
        return null;
    }

    private static final class SessionExpired extends RuntimeException {}
}
