package io.livermore.receiver;

import io.livermore.config.LivermoreProperties;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Receiver agent: publishes an agent card and quotes payment terms for a task.
 * Pricing is deliberately simple: base price + 0.01 USD per started 200 characters.
 */
@RestController
public class ReceiverController {

    private static final Logger log = LoggerFactory.getLogger(ReceiverController.class);
    private static final String DEMO_PAY_TO = "0x000000000000000000000000000000000000dEaD";

    private final LivermoreProperties props;
    private final Clock clock;

    public ReceiverController(LivermoreProperties props, Clock clock) {
        this.props = props;
        this.clock = clock;
    }

    public record QuoteRequest(@NotBlank @Size(max = 2000) String task) {}

    @GetMapping("/.well-known/agent-card.json")
    public Map<String, Object> agentCard() {
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("name", "Livermore Receiver Agent");
        card.put("description", "Quotes a price for a task and gets paid through HSP (HashKey Settlement Platform).");
        card.put("url", props.receiver().baseUrl() + "/a2a/receiver");
        card.put("version", "0.1.0");
        card.put("capabilities", Map.of("streaming", false));
        card.put("defaultInputModes", List.of("application/json"));
        card.put("defaultOutputModes", List.of("application/json"));
        card.put("skills", List.of(Map.of(
                "id", "quote-task",
                "name", "Quote a task",
                "description", "POST {task} to /a2a/receiver/quote and receive payment terms (USD, pay_to, merchant_name).",
                "tags", List.of("payments", "hsp", "x402"))));
        card.put("payment", Map.of(
                "settlement", "HSP Agentic Payment (x402 v2)",
                "merchant_name", props.merchantName(),
                "pay_to", payTo(),
                "currency", "USD"));
        return card;
    }

    @PostMapping("/a2a/receiver/quote")
    public Quote quote(@Valid @RequestBody QuoteRequest req) {
        BigDecimal perBlock = new BigDecimal("0.01");
        int blocks = (req.task().length() + 199) / 200;
        BigDecimal price = props.receiver().basePriceUsd().add(perBlock.multiply(BigDecimal.valueOf(blocks)))
                .setScale(2, RoundingMode.HALF_UP);
        Quote q = new Quote("q_" + UUID.randomUUID(), props.merchantName(), payTo(), price, "USD", req.task(),
                clock.instant().plus(10, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS).toString());
        log.info("Receiver quoted {} USD for task ({} chars)", price, req.task().length());
        return q;
    }

    private String payTo() {
        String payTo = props.receiver().payTo();
        if (payTo != null && !payTo.isBlank()) {
            return payTo.trim();
        }
        if (props.hsp().isMock()) {
            return DEMO_PAY_TO;
        }
        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "LIVERMORE_PAY_TO is not configured");
    }
}
