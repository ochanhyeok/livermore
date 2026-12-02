package io.livermore.receiver;

import io.livermore.config.LivermoreProperties;
import java.util.Map;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/** Payer side of A2A: asks a receiver agent for payment terms over HTTP. */
@Component
public class QuoteClient {

    private final RestClient http = RestClient.create();
    private final String defaultReceiver;

    public QuoteClient(LivermoreProperties props) {
        this.defaultReceiver = props.receiver().baseUrl();
    }

    public String defaultReceiver() {
        return defaultReceiver;
    }

    public Quote requestQuote(String receiverBaseUrl, String task) {
        String base = receiverBaseUrl == null || receiverBaseUrl.isBlank() ? defaultReceiver : receiverBaseUrl;
        return http.post()
                .uri(base.replaceAll("/+$", "") + "/a2a/receiver/quote")
                .body(Map.of("task", task))
                .retrieve()
                .body(Quote.class);
    }
}
