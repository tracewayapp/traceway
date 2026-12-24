package com.tracewayapp.traceway.dashboards;

import com.tracewayapp.traceway.telemetry.read.EmbeddedHistogramReads;
import com.tracewayapp.traceway.telemetry.read.HistogramReads;
import dagger.Binds;

/** The dashboards side of an embedded telemetry store. */
@dagger.Module
public abstract class EmbeddedDashboardsBindings {
    private EmbeddedDashboardsBindings() {}

    @Binds
    abstract HistogramReads histogramReads(EmbeddedHistogramReads implementation);
}
