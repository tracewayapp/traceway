package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.config.Log;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import org.jdbi.v3.core.Handle;

/**
 * {@code hooks.RegisterAlertHook} / {@code hooks.AlertFired}: extensions that persist work of their own in the
 * transaction of a firing alert. Network calls belong in a worker after the commit.
 */
@Singleton
public final class AlertHooks {
    /**
     * A durable firing, shared by ordinary delivery and on-call pages. A rule with several channels fires once per
     * channel, each with its own {@code deliveryId}.
     */
    public record Alert(UUID projectId, int ruleId, String deliveryId, String ruleType, String issueHash, String subject,
                        String body) {}

    public interface Hook {
        void run(Handle tx, Alert alert) throws Exception;
    }

    private final List<Hook> hooks = new CopyOnWriteArrayList<>();
    private final AtomicLong calls = new AtomicLong();

    @Inject
    AlertHooks() {
}

    public void register(Hook hook) {
        hooks.add(hook);
    }

    void clear() {
        hooks.clear();
    }

    /**
     * Runs every hook in a savepoint of its own: one that fails is rolled back, reported and skipped, because the alert
     * it rides on matters more. Throws only when the transaction itself is unusable.
     */
    public void fired(Handle tx, Alert alert) {
        for (Hook hook : hooks) {
            String savepoint = "alert_hook_" + calls.incrementAndGet();
            tx.execute("SAVEPOINT " + savepoint);
            try {
                hook.run(tx, alert);
                tx.execute("RELEASE SAVEPOINT " + savepoint);
            } catch (Exception | Error e) {
                Log.error("alert hook failed (delivery=" + alert.deliveryId() + ", rule=" + alert.ruleId() + ")", e);
                try {
                    tx.execute("ROLLBACK TO SAVEPOINT " + savepoint);
                    tx.execute("RELEASE SAVEPOINT " + savepoint);
                } catch (RuntimeException broken) {
                    // The message only: a unique violation inside the hook must not look like the caller's own.
                    throw new IllegalStateException("rolling back a failed alert hook: " + broken.getClass().getSimpleName());
                }
            }
        }
    }
}
