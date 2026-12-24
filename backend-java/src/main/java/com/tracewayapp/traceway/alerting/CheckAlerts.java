package com.tracewayapp.traceway.alerting;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.UUID;
import org.jdbi.v3.core.Handle;

/** Alerts of a monitor's state change ({@code notifications.PersistCheckStateChange}). */
@Singleton
public final class CheckAlerts {
    private final CheckStateAlerts checkStateAlerts;

    @Inject
    CheckAlerts(CheckStateAlerts checkStateAlerts) {
        this.checkStateAlerts = checkStateAlerts;
    }

    /**
     * A recorded state change of a synthetic check.
     *
     * @param to       {@code up} or {@code down}; {@code up} is a recovery
     * @param errorMsg the probe error of a check that went down
     */
    public record Transition(int checkId, UUID projectId, String checkName, int consecutiveFailures, String to,
                             String errorMsg) {
        boolean recovered() {
            return to.equals("up");
        }
    }

    /**
     * Schedules every {@code check_down} rule of the project inside the transaction that records the transition: an
     * escalation rule opens its page (or, on recovery, resolves it), any other rule queues an outbox delivery. Opens no
     * transaction of its own and sends nothing.
     *
     * <p>A rule that cannot be scheduled is skipped and recorded as failed; the call throws only when the main database
     * fails or a recovery cannot resolve its page, and then the run must not commit.
     *
     * @return what to run once the transaction has committed (wakes the workers, writes history rows)
     */
    public Runnable persistStateChange(Handle tx, Transition transition) throws Exception {
        return checkStateAlerts.persist(tx, transition);
    }
}
