package io.livermore.payment;

import io.livermore.config.LivermoreProperties;
import io.livermore.receiver.Quote;
import io.livermore.receiver.QuoteClient;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

/** Payer agent entry point: idempotent payment creation from a receiver quote. */
@Service
public class PaymentService {

    private final PaymentRepository payments;
    private final PaymentJournal journal;
    private final PaymentEngine engine;
    private final QuoteClient quotes;
    private final PayerPolicy policy;
    private final Chaos chaos;
    private final LivermoreProperties props;
    private final Clock clock;

    public PaymentService(PaymentRepository payments, PaymentJournal journal, PaymentEngine engine, QuoteClient quotes,
                          PayerPolicy policy, Chaos chaos, LivermoreProperties props, Clock clock) {
        this.payments = payments;
        this.journal = journal;
        this.engine = engine;
        this.quotes = quotes;
        this.policy = policy;
        this.chaos = chaos;
        this.props = props;
        this.clock = clock;
    }

    public record Created(Payment payment, boolean replayed) {}

    /**
     * Same Idempotency-Key -> same payment, never a second order. A different body under the
     * same key is refused instead of silently returning the old payment.
     */
    public Created create(String idempotencyKey, String task, String receiverUrl, String chaosCrashAt) {
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 200) {
            throw InvalidPaymentRequestException.client("Idempotency-Key header is required (max 200 chars)");
        }
        String hash = requestHash(task, receiverUrl);
        Optional<Payment> existing = payments.findByIdempotencyKey(idempotencyKey);
        if (existing.isPresent()) {
            return replay(existing.get(), hash);
        }

        Quote quote = quotes.requestQuote(receiverUrl, task);
        policy.validateQuote(quote);
        Payment p = Payment.fromQuote(UUID.randomUUID().toString(), idempotencyKey, hash, receiverUrl, quote,
                props.merchantName(), chaos.enabled() ? normalize(chaosCrashAt) : null, clock.instant());
        Optional<String> refusal = policy.refuseQuote(quote);
        refusal.ifPresent(r -> p.reject());

        try {
            journal.commit(p, refusal.map(r -> "payer policy refused quote " + quote.quoteId() + ": " + r)
                    .orElse("quote " + quote.quoteId() + " accepted: " + quote.amountUsd() + " USD to " + quote.payTo()
                            + " (cap " + policy.maxPerPaymentUsd() + " USD)"
                            + (p.getChaosCrashAt() != null ? " [chaos: crash at " + p.getChaosCrashAt() + "]" : "")));
        } catch (DataIntegrityViolationException race) {
            // Concurrent request with the same key; the unique constraint picked the winner.
            return replay(payments.findByIdempotencyKey(idempotencyKey).orElseThrow(() -> race), hash);
        }
        return new Created(refusal.isPresent() ? p : engine.advance(p.getId()), false);
    }

    private static Created replay(Payment p, String hash) {
        if (!p.sameRequest(hash)) {
            throw new PaymentConflictException("Idempotency-Key already used for a different request (payment " + p.getId() + ")");
        }
        return new Created(p, true);
    }

    private static String normalize(String chaosCrashAt) {
        return chaosCrashAt == null || chaosCrashAt.isBlank() ? null : chaosCrashAt.trim().toUpperCase();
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
