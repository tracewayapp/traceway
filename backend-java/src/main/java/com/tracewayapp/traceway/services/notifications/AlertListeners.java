package com.tracewayapp.traceway.services.notifications;

import com.tracewayapp.traceway.config.Log;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

/** Tells the application around the server about firing alerts. */
@Service
public class AlertListeners {
    private final TransactionTemplate savepoint;
    private final List<AlertListener> listeners;

    AlertListeners(PlatformTransactionManager transactionManager, List<AlertListener> listeners) {
        this.savepoint = new TransactionTemplate(transactionManager);
        savepoint.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        this.listeners = listeners;
    }

    /**
     * Runs every listener in a savepoint of its own: one that fails is rolled back, reported and skipped, because the alert
     * matters more. Throws only when the transaction itself is unusable.
     */
    public void fired(AlertListener.Alert alert) {
        for (AlertListener listener : listeners) {
            try {
                savepoint.executeWithoutResult(status -> notify(listener, alert, status));
            } catch (TransactionException unusable) {
                // Without the cause: a unique violation in the listener must not look like the caller's own.
                throw new IllegalStateException("rolling back a failed alert listener: " + unusable.getClass().getSimpleName());
            }
        }
    }

    private static void notify(AlertListener listener, AlertListener.Alert alert, TransactionStatus status) {
        try {
            listener.fired(alert);
        } catch (RuntimeException | Error e) {
            Log.error("alert listener failed (delivery=" + alert.deliveryId() + ", rule=" + alert.ruleId() + ")", e);
            status.setRollbackOnly();
        }
    }
}
