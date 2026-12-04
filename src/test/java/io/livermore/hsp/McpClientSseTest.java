package io.livermore.hsp;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class McpClientSseTest {

    @Test
    void parsesSingleEventEndingWithBlankLine_asSentByLiveHsp() {
        String body = "event: message\ndata: {\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"ok\":true}}\n\n";
        assertThat(McpClient.parseSse(body, 1).path("result").path("ok").asBoolean()).isTrue();
    }

    @Test
    void parsesEventWithoutTrailingBlankLineAndCrLf() {
        String body = "event: message\r\ndata: {\"jsonrpc\":\"2.0\",\"id\":7,\"result\":{}}";
        assertThat(McpClient.parseSse(body, 7).path("id").asLong()).isEqualTo(7);
    }

    @Test
    void picksTheResponseMatchingTheRequestId() {
        String body = "data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/message\"}\n\n"
                + "data: {\"jsonrpc\":\"2.0\",\"id\":3,\"result\":{\"x\":1}}\n\n";
        assertThat(McpClient.parseSse(body, 3).path("result").path("x").asInt()).isEqualTo(1);
    }
}
