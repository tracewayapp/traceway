package com.tracewayapp.traceway.ops;

import com.tracewayapp.traceway.ingest.IngestMetrics;
import com.tracewayapp.traceway.ops.report.IngestTelemetry;
import dagger.Binds;

/** What ingest and the reports hand to self-monitoring. */
@dagger.Module
public abstract class OpsBindings {
    private OpsBindings() {}

    @Binds
    abstract IngestMetrics ingestMetrics(IngestTelemetry implementation);
}
