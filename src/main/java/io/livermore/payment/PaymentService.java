package io.livermore.payment;

import io.livermore.config.LivermoreProperties;
import io.livermore.receiver.Quote;
import io.livermore.receiver.QuoteClient;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** Payer agent entry point: idempotent payment creation from a receiver quote. */
@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    private final PaymentRepository payments;
    private final PaymentEventRepository events;
    private final PaymentEngine engine;
    private final QuoteClient quotes;
    private final Chaos chaos;
    private final LivermoreProperties props;

    public PaymentService(PaymentRepository payments, PaymentEventRepository events, PaymentEngine engine,
                          QuoteClient quotes, Chaos chaos, LivermoreProperties props) {
        this.payments = payments;
        this.events = events;
        this.engine = engine;
        this.quotes = quotes;
        this.chaos = chaos;
        this.props = props;
    }

    public record Created(Payment payment, boolean replayed) {}

    /**
     * Same Idempotency-Key -> same payment, never a second order. A different body under the
     * same key is refused (409) instead of silently returning the old payment.
     */
    public Created create(String idempotencyKey, String task, String receiverUrl, String chaosCrashAt) {
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 200) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Idempotency-Key header is required (max 200 chars)");
        }
        String hash = requestHash(task, receiverUrl);
        Optional<Payment> existing = payments.findByIdempotencyKey(idempotencyKey);
        if (existing.isPresent()) {
            return replay(existing.get(), hash);
        }

        Quote quote = quotes.requestQuote(receiverUrl, task);
        validate(quote);

        Payment p = new Payment(UUID.randomUUID().toString(), idempotencyKey, hash, task, receiverUrl);
        p.setQuoteId(quote.quoteId());
        p.setMerchantName(props.merchantName());
        p.setPayTo(quote.payTo());
        p.setAmountUsd(quote.amountUsd());
        if (chaos.enabled() && chaosCrashAt != null && !chaosCrashAt.isBlank()) {
            p.setChaosCrashAt(chaosCrashAt.trim().toUpperCase());
        }
        BigDecimal cap = props.payer().maxPerPaymentUsd();
        boolean overCap = quote.amountUsd().compareTo(cap) > 0;
        if (overCap) {
            p.setStatus(PaymentStatus.REJECTED);
        }
        try {
            payments.saveAndFlush(p);
        } catch (DataIntegrityViolationException race) {
            // Two requests with the same key raced; the unique constraint picked a winner.
            return replay(payments.findByIdempotencyKey(idempotencyKey).orElseThrow(() -> race), hash);
        }
        events.save(new PaymentEvent(p.getId(), null, p.getStatus(), overCap
                ? "payer policy refused quote " + quote.quoteId() + ": " + quote.amountUsd() + " USD > cap " + cap + " USD"
                : "quote " + quote.quoteId() + " accepted: " + quote.amountUsd() + " USD to " + quote.payTo()
                  + " (cap " + cap + " USD)" + (p.getChaosCrashAt() != null ? " [chaos: crash at " + p.getChaosCrashAt() + "]" : "")));
        log.info("payment {} created for key {} ({} USD)", p.getId(), idempotencyKey, quote.amountUsd());
        if (overCap) {
            return new Created(p, false);
        }
        return new Created(engine.advance(p.getId()), false);
    }

    private Created replay(Payment p, String hash) {
        if (p.getRequestHash() != null && !p.getRequestHash().equals(hash)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Idempotency-Key already used for a different request (payment " + p.getId() + ")");
        }
        return new Created(p, true);
    }

    private static void validate(Quote q) {
        if (q == null || q.payTo() == null || !q.payTo().matches("^0x[0-9a-fA-F]{40}$")) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "receiver quote has no valid pay_to");
        }
        if (q.amountUsd() == null || q.amountUsd().signum() <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "receiver quote has no positive amount");
        }
        if (q.currency() != null && !"USD".equalsIgnoreCase(q.currency())) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "receiver quote currency must be USD");
        }
    }

    static String requestHash(String task, String receiverUrl) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(String.valueOf(task).getBytes(StandardCharsets.UTF_8));
            md.update((byte) 0);
            md.update(String.valueOf(receiverUrl).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
