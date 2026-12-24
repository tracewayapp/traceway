package com.tracewayapp.traceway.monitors;

import com.tracewayapp.traceway.monitors.store.CheckResultRepository;
import com.tracewayapp.traceway.monitors.store.EmbeddedCheckResultRepository;
import dagger.Binds;

/** The monitors side of an embedded telemetry store. */
@dagger.Module
public abstract class EmbeddedMonitorsBindings {
    private EmbeddedMonitorsBindings() {}

    @Binds
    abstract CheckResultRepository checkResultRepository(EmbeddedCheckResultRepository implementation);
}
