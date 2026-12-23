package com.tracewayapp.traceway.monitors;

import com.tracewayapp.traceway.db.Repositories;
import org.jdbi.v3.core.Handle;

import java.time.Instant;
import java.util.UUID;

/**
 * What the on-call domain does when a monitor is deleted: resolve the open pages of the project's {@code check_down}
 * rules for it ({@code oncall.AutoResolveByDedupKeyTx} with the token {@link #dedupToken}). It registers its
 * implementation in its module's {@code init} with {@code Repositories.register(CheckDeletion.class, impl)}; until then
 * nothing happens. State changes go through {@code alerting.CheckAlerts}.
 */
@FunctionalInterface
public interface CheckDeletion {
    /** Runs inside the transaction that deletes the check, before the row is gone. Must not open its own. */
    void beforeDelete(Handle tx, UUID projectId, int checkId, Instant at);

    /** {@code "check:<id>"}, the dedup token of a check's alerts. */
    static String dedupToken(int checkId) {
        return "check:" + checkId;
    }

    static CheckDeletion get() {
        return Repositories.has(CheckDeletion.class) ? Repositories.get(CheckDeletion.class)
                : (tx, projectId, checkId, at) -> {};
    }
}
