package com.tracewayapp.traceway.queries;

import com.tracewayapp.traceway.queries.logquery.ClickHouseLogStore;
import com.tracewayapp.traceway.queries.logquery.LogStore;
import com.tracewayapp.traceway.queries.promquery.ClickHouseMetricStore;
import com.tracewayapp.traceway.queries.promquery.MetricStore;
import com.tracewayapp.traceway.queries.tracequery.ClickHouseSpanStore;
import com.tracewayapp.traceway.queries.tracequery.SpanStore;
import dagger.Binds;

/** The queries side of ClickHouse. */
@dagger.Module
public abstract class ClickHouseQueriesBindings {
    private ClickHouseQueriesBindings() {}

    @Binds
    abstract MetricStore metricStore(ClickHouseMetricStore implementation);

    @Binds
    abstract LogStore logStore(ClickHouseLogStore implementation);

    @Binds
    abstract SpanStore spanStore(ClickHouseSpanStore implementation);
}
