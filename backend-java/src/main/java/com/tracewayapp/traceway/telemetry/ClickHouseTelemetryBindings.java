package com.tracewayapp.traceway.telemetry;

import com.tracewayapp.traceway.telemetry.read.AiReads;
import com.tracewayapp.traceway.telemetry.read.ClickHouseAiReads;
import com.tracewayapp.traceway.telemetry.read.ClickHouseEndpointReads;
import com.tracewayapp.traceway.telemetry.read.ClickHouseExceptionReads;
import com.tracewayapp.traceway.telemetry.read.ClickHouseLogReads;
import com.tracewayapp.traceway.telemetry.read.ClickHouseMetricReads;
import com.tracewayapp.traceway.telemetry.read.ClickHouseProfileReads;
import com.tracewayapp.traceway.telemetry.read.ClickHouseSessionReads;
import com.tracewayapp.traceway.telemetry.read.ClickHouseSpanReads;
import com.tracewayapp.traceway.telemetry.read.ClickHouseTaskReads;
import com.tracewayapp.traceway.telemetry.read.EndpointReads;
import com.tracewayapp.traceway.telemetry.read.ExceptionReads;
import com.tracewayapp.traceway.telemetry.read.LogReads;
import com.tracewayapp.traceway.telemetry.read.MetricReads;
import com.tracewayapp.traceway.telemetry.read.ProfileReads;
import com.tracewayapp.traceway.telemetry.read.SessionReads;
import com.tracewayapp.traceway.telemetry.read.SpanReads;
import com.tracewayapp.traceway.telemetry.read.TaskReads;
import dagger.Binds;

/** The telemetry side of ClickHouse. */
@dagger.Module
public abstract class ClickHouseTelemetryBindings {
    private ClickHouseTelemetryBindings() {}

    @Binds
    abstract EndpointReads endpointReads(ClickHouseEndpointReads implementation);

    @Binds
    abstract TaskReads taskReads(ClickHouseTaskReads implementation);

    @Binds
    abstract ExceptionReads exceptionReads(ClickHouseExceptionReads implementation);

    @Binds
    abstract AiReads aiReads(ClickHouseAiReads implementation);

    @Binds
    abstract SessionReads sessionReads(ClickHouseSessionReads implementation);

    @Binds
    abstract SpanReads spanReads(ClickHouseSpanReads implementation);

    @Binds
    abstract LogReads logReads(ClickHouseLogReads implementation);

    @Binds
    abstract MetricReads metricReads(ClickHouseMetricReads implementation);

    @Binds
    abstract ProfileReads profileReads(ClickHouseProfileReads implementation);
}
