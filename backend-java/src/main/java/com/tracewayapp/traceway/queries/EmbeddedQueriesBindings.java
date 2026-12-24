package com.tracewayapp.traceway.queries;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.queries.logquery.EmbeddedLogStore;
import com.tracewayapp.traceway.queries.logquery.LogStore;
import com.tracewayapp.traceway.queries.promquery.EmbeddedMetricStore;
import com.tracewayapp.traceway.queries.promquery.MetricStore;
import com.tracewayapp.traceway.queries.tracequery.EmbeddedSpanStore;
import com.tracewayapp.traceway.queries.tracequery.SpanStore;
import dagger.Provides;
import jakarta.inject.Singleton;

/** The queries side of an embedded telemetry store. */
@dagger.Module
public abstract class EmbeddedQueriesBindings {
    private EmbeddedQueriesBindings() {}

    @Provides
    @Singleton
    static MetricStore metrics(Db db) {
        return EmbeddedMetricStore.of(db.telemetry());
    }

    @Provides
    @Singleton
    static LogStore logs(Db db) {
        return EmbeddedLogStore.of(db.telemetry());
    }

    @Provides
    @Singleton
    static SpanStore spans(Db db) {
        return new EmbeddedSpanStore(db.telemetry());
    }
}
