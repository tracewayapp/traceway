package com.tracewayapp.traceway.outbox;

import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.db.Rows;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.jdbi.v3.core.Handle;

public interface OutboxRepository {
    static OutboxRepository get() {
        return Repositories.get(OutboxRepository.class);
    }

    record Counts(int pending, int sending, int failed) {}

    int enqueue(Handle tx, OutboxDelivery row);

    /** Pages first, then oldest first. */
    List<OutboxDelivery> findDue(Handle tx, Instant now, int limit);

    /** Claims one row; false when a concurrent cancel won, and then it must not be sent. */
    boolean markSending(Handle tx, int id, Instant now);

    /** False when the row was cancelled during the send: it stays cancelled even though the send landed. */
    boolean markSent(Handle tx, int id, Instant now);

    /** Back to pending at {@code nextAttemptAt}, or terminal when it is null; false when a cancel won. */
    boolean markFailed(Handle tx, int id, String error, Instant nextAttemptAt, Instant now);

    List<OutboxDelivery> findCancellable(Handle tx, String cancelKey);

    void cancelByKey(Handle tx, String cancelKey, Instant now);

    /** A deleted project's rule deliveries; page rows carry no project id and are cancelled by key. */
    void cancelByProject(Handle tx, UUID projectId, Instant now);

    /** Rows whose sender died become due again. Attempts are kept, so a crash loop still ends in failure. */
    void reclaimStaleSending(Handle tx, Instant cutoff, Instant now);

    /** The newest row of every rule, whatever its status: seeds the cooldowns at boot. */
    Map<Integer, Instant> lastEnqueuedPerRule(Handle tx);

    Counts countsForHealth(Handle tx);

    Optional<OutboxDelivery> oldestPending(Handle tx);

    /** Deletes finished rows past retention ({@code retention/outbox.go}). */
    int pruneTerminal(Handle tx, Instant sentCutoff, Instant failedCutoff);
}
