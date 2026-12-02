package io.livermore.payment;

import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * On startup: resume every in-flight payment from its persisted state.
 * Periodically: keep driving automatic states (polling, in-doubt resolution, on-chain record).
 */
@Component
public class RecoveryWorker {

    private static final Logger log = LoggerFactory.getLogger(RecoveryWorker.class);

    private final PaymentRepository payments;
    private final PaymentEventRepository events;
    private final PaymentEngine engine;

    public RecoveryWorker(PaymentRepository payments, PaymentEventRepository events, PaymentEngine engine) {
        this.payments = payments;
        this.events = events;
        this.engine = engine;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void recoverOnStartup() {
        List<Payment> inFlight = payments.findByStatusIn(PaymentStatus.AUTOMATIC);
        log.info("RECOVERY: {} in-flight payment(s) found on startup", inFlight.size());
        for (Payment p : inFlight) {
            events.save(new PaymentEvent(p.getId(), p.getStatus(), p.getStatus(),
                    "process restarted; resuming from persisted state " + p.getStatus()
                            + (PaymentStatus.SUBMIT_FENCED.contains(p.getStatus()) ? " (query only, no resubmission)" : "")));
            run(p);
        }
    }

    @Scheduled(fixedDelayString = "${livermore.scheduler.tick:3s}", initialDelayString = "${livermore.scheduler.tick:3s}")
    public void tick() {
        payments.findByStatusIn(PaymentStatus.AUTOMATIC).forEach(this::run);
    }

    private void run(Payment p) {
        try {
            engine.tryAdvance(p.getId());
        } catch (RuntimeException e) {
            log.warn("worker could not advance {}: {}", p.getId(), e.toString());
        }
    }
}
