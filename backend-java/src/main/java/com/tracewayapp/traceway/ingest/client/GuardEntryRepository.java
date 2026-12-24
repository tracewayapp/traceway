package com.tracewayapp.traceway.ingest.client;

import com.tracewayapp.traceway.clientmetrics.GuardEntry;
import org.jdbi.v3.core.Handle;

import java.time.Instant;
import java.util.List;

/** client_metric_guard_entries: what the client metrics guard has admitted, shared by the backend instances. */
public interface GuardEntryRepository {
    /** An entry another instance already wrote is left as it is. */
    void insert(Handle tx, List<GuardEntry> entries, Instant now);

    /** The entries of a day and the registrations (day 0) created after {@code since}. */
    List<GuardEntry> findSince(Handle tx, long day, Instant since);

    /** Deletes the daily entries of earlier days. Registrations stay. */
    void pruneBefore(Handle tx, long day);
}
