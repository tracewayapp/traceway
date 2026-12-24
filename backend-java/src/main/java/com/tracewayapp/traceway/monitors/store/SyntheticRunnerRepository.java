package com.tracewayapp.traceway.monitors.store;

import com.tracewayapp.traceway.monitors.model.SyntheticRunner;
import org.jdbi.v3.core.Handle;

import java.time.Instant;

/** {@code synthetic_runners}: which remote runners were seen, and when. */
public interface SyntheticRunnerRepository {
    /** Registers a runner on first contact, refreshes its row afterwards. An empty version keeps the stored one. */
    SyntheticRunner upsertSeen(Handle tx, String name, String version, Instant now);

    int countOnline(Handle tx, Instant since);
}
