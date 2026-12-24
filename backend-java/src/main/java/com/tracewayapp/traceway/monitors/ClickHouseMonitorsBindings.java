package com.tracewayapp.traceway.monitors;

import com.tracewayapp.traceway.monitors.store.CheckResultRepository;
import com.tracewayapp.traceway.monitors.store.ClickHouseCheckResultRepository;
import dagger.Binds;

/** The monitors side of ClickHouse. */
@dagger.Module
public abstract class ClickHouseMonitorsBindings {
    private ClickHouseMonitorsBindings() {}

    @Binds
    abstract CheckResultRepository checkResultRepository(ClickHouseCheckResultRepository implementation);
}
