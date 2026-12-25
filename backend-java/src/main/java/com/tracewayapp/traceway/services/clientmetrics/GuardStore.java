package com.tracewayapp.traceway.services.clientmetrics;

import com.tracewayapp.traceway.models.clientmetrics.GuardEntry;
import java.time.Instant;
import java.util.List;

/** Shares what the guard admitted between instances and across restarts. */
interface GuardStore {
    void save(List<GuardEntry> entries);

    /** The entries of the day and the registrations, created after {@code since}. */
    List<GuardEntry> load(long day, Instant since);

    void prune(long beforeDay);
}
