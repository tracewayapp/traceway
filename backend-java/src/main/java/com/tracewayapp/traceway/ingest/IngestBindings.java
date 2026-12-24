package com.tracewayapp.traceway.ingest;

import com.tracewayapp.traceway.ingest.client.GuardEntryRepository;
import com.tracewayapp.traceway.ingest.client.SqlGuardEntryRepository;
import com.tracewayapp.traceway.ingest.registry.MetricRegistryRepository;
import com.tracewayapp.traceway.ingest.registry.SqlMetricRegistryRepository;
import com.tracewayapp.traceway.symbolication.upload.SourceMapRepository;
import com.tracewayapp.traceway.symbolication.upload.SqlSourceMapRepository;
import dagger.Binds;

/** The repositories of ingest in the main database. */
@dagger.Module
public abstract class IngestBindings {
    private IngestBindings() {}

    @Binds
    abstract MetricRegistryRepository metricRegistryRepository(SqlMetricRegistryRepository implementation);

    @Binds
    abstract GuardEntryRepository guardEntryRepository(SqlGuardEntryRepository implementation);

    @Binds
    abstract SourceMapRepository sourceMapRepository(SqlSourceMapRepository implementation);
}
