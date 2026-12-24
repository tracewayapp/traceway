package com.tracewayapp.traceway.telemetry;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.telemetry.read.AiReads;
import com.tracewayapp.traceway.telemetry.read.EmbeddedAiReads;
import com.tracewayapp.traceway.telemetry.read.EmbeddedDialect;
import com.tracewayapp.traceway.telemetry.read.EmbeddedEndpointReads;
import com.tracewayapp.traceway.telemetry.read.EmbeddedExceptionReads;
import com.tracewayapp.traceway.telemetry.read.EmbeddedLogReads;
import com.tracewayapp.traceway.telemetry.read.EmbeddedMetricReads;
import com.tracewayapp.traceway.telemetry.read.EmbeddedProfileReads;
import com.tracewayapp.traceway.telemetry.read.EmbeddedSessionReads;
import com.tracewayapp.traceway.telemetry.read.EmbeddedSpanReads;
import com.tracewayapp.traceway.telemetry.read.EmbeddedSql;
import com.tracewayapp.traceway.telemetry.read.EmbeddedTaskReads;
import com.tracewayapp.traceway.telemetry.read.EndpointReads;
import com.tracewayapp.traceway.telemetry.read.ExceptionReads;
import com.tracewayapp.traceway.telemetry.read.LogReads;
import com.tracewayapp.traceway.telemetry.read.MetricReads;
import com.tracewayapp.traceway.telemetry.read.ProfileReads;
import com.tracewayapp.traceway.telemetry.read.SessionReads;
import com.tracewayapp.traceway.telemetry.read.SpanReads;
import com.tracewayapp.traceway.telemetry.read.TaskReads;
import dagger.Binds;
import dagger.Provides;
import jakarta.inject.Singleton;

/** The telemetry side of an embedded telemetry store. */
@dagger.Module
public abstract class EmbeddedTelemetryBindings {
    private EmbeddedTelemetryBindings() {}

    @Binds
    abstract EndpointReads endpointReads(EmbeddedEndpointReads implementation);

    @Binds
    abstract TaskReads taskReads(EmbeddedTaskReads implementation);

    @Binds
    abstract ExceptionReads exceptionReads(EmbeddedExceptionReads implementation);

    @Binds
    abstract AiReads aiReads(EmbeddedAiReads implementation);

    @Binds
    abstract SessionReads sessionReads(EmbeddedSessionReads implementation);

    @Binds
    abstract SpanReads spanReads(EmbeddedSpanReads implementation);

    @Binds
    abstract LogReads logReads(EmbeddedLogReads implementation);

    @Binds
    abstract MetricReads metricReads(EmbeddedMetricReads implementation);

    @Binds
    abstract ProfileReads profileReads(EmbeddedProfileReads implementation);

    @Provides
    @Singleton
    static EmbeddedDialect dialect(Db db, EmbeddedSql sql) {
        return EmbeddedDialect.of(db.storage(), sql);
    }
}
