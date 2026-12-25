package com.tracewayapp.traceway.services.notifications;

import java.util.UUID;

/**
 * Hears of every firing alert, in its transaction and a savepoint of its own: a listener that fails loses its own rows and never
 * the alert. Network calls belong in a worker after the commit.
 */
@FunctionalInterface
public interface AlertListener {
    /**
     * A durable firing, shared by ordinary delivery and on-call pages. A rule with several channels fires once per channel, each
     * with a {@code deliveryId} of its own.
     */
    record Alert(UUID projectId, int ruleId, String deliveryId, String ruleType, String issueHash, String subject, String body) {}

    void fired(Alert alert);
}
