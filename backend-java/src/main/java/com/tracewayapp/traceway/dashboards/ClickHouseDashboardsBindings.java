package com.tracewayapp.traceway.dashboards;

import com.tracewayapp.traceway.telemetry.read.ClickHouseHistogramReads;
import com.tracewayapp.traceway.telemetry.read.HistogramReads;
import dagger.Binds;

/** The dashboards side of ClickHouse. */
@dagger.Module
public abstract class ClickHouseDashboardsBindings {
    private ClickHouseDashboardsBindings() {}

    @Binds
    abstract HistogramReads histogramReads(ClickHouseHistogramReads implementation);
}
