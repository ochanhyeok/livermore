package io.livermore.payment;

import io.livermore.config.LivermoreProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Demo crash injection. A request may name a point (header X-Chaos-Crash-At); when the payment
 * reaches it, the JVM halts immediately like kill -9: no shutdown hooks, no further DB writes.
 * Disabled unless CHAOS_ENABLED=true. Tests set halt=false to get an exception instead.
 */
@Component
public class Chaos {

    public static final String BEFORE_SUBMIT = "BEFORE_SUBMIT";
    /** submit_payment reached the gateway, the process dies before saving SUBMITTED. */
    public static final String AFTER_SUBMIT = "AFTER_SUBMIT";
    public static final String AFTER_SIGN = "AFTER_SIGN";

    private static final Logger log = LoggerFactory.getLogger(Chaos.class);

    private final LivermoreProperties.Chaos cfg;

    public Chaos(LivermoreProperties props) {
        this.cfg = props.chaos();
    }

    public boolean enabled() {
        return cfg.enabled();
    }

    /** The crash point is cleared in the DB first so the restarted process does not crash again. */
    void maybeCrash(Payment p, String point, Runnable clearAndSave) {
        if (!cfg.enabled() || !point.equals(p.getChaosCrashAt())) {
            return;
        }
        clearAndSave.run();
        log.error("CHAOS: simulating a hard crash at {} for payment {} (state in DB: {})", point, p.getId(), p.getStatus());
        if (cfg.halt()) {
            Runtime.getRuntime().halt(137);
        }
        throw new SimulatedCrash(point);
    }

    public static class SimulatedCrash extends Error {
        public SimulatedCrash(String point) {
            super("simulated crash at " + point);
        }
    }
}
