package io.livermore.payment;

import java.time.Clock;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Persists a payment and appends to its audit trail in one place. Each call commits on its own
 * (there is no surrounding transaction), which is what "persist before the next external call"
 * relies on.
 */
@Component
public class PaymentJournal {

    private static final Logger log = LoggerFactory.getLogger(PaymentJournal.class);

    private final PaymentRepository payments;
    private final PaymentEventRepository events;
    private final Clock clock;

    public PaymentJournal(PaymentRepository payments, PaymentEventRepository events, Clock clock) {
        this.payments = payments;
        this.events = events;
        this.clock = clock;
    }

    public Payment load(String id) {
        return payments.findById(id).orElseThrow(() -> new PaymentNotFoundException(id));
    }

    public List<PaymentEvent> history(String id) {
        return events.findByPaymentIdOrderByIdAsc(id);
    }

    /** Saves the payment and records either the transition it went through or a note. */
    public void commit(Payment p, String note) {
        PaymentStatus from = p.persistedStatus();
        save(p);
        events.save(new PaymentEvent(p.getId(), from, p.getStatus(), note));
        if (from != p.getStatus()) {
            log.info("[{}] {} -> {} : {}", shortId(p), from, p.getStatus(), note);
        } else {
            log.info("[{}] {} : {}", shortId(p), p.getStatus(), note);
        }
    }

    /** Records why the payment is not moving; repeated identical messages are not re-logged. */
    public void waiting(Payment p, String message) {
        boolean changed = p.waitingOn(message, clock.instant());
        save(p);
        if (changed) {
            events.save(new PaymentEvent(p.getId(), p.getStatus(), p.getStatus(), "WAIT/ERROR: " + message));
            log.warn("[{}] {} : {}", shortId(p), p.getStatus(), message);
        }
    }

    /** Saves without an event. */
    public void save(Payment p) {
        p.touch(clock.instant());
        p.syncVersion(payments.saveAndFlush(p).getVersion());
        p.markPersisted();
    }

    private static String shortId(Payment p) {
        return p.getId().substring(0, 8);
    }
}
