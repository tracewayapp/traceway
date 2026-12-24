package com.tracewayapp.traceway.ingest;

import com.tracewayapp.traceway.telemetry.store.AiTraceRepository;
import com.tracewayapp.traceway.telemetry.store.ClickHouseAiTraceRepository;
import com.tracewayapp.traceway.telemetry.store.ClickHouseEndpointRepository;
import com.tracewayapp.traceway.telemetry.store.ClickHouseExceptionRepository;
import com.tracewayapp.traceway.telemetry.store.ClickHouseLogRecordRepository;
import com.tracewayapp.traceway.telemetry.store.ClickHouseMetricHistogramRepository;
import com.tracewayapp.traceway.telemetry.store.ClickHouseMetricPointRepository;
import com.tracewayapp.traceway.telemetry.store.ClickHouseProfileRepository;
import com.tracewayapp.traceway.telemetry.store.ClickHouseSessionReasonRepository;
import com.tracewayapp.traceway.telemetry.store.ClickHouseSessionRecordingRepository;
import com.tracewayapp.traceway.telemetry.store.ClickHouseSessionRepository;
import com.tracewayapp.traceway.telemetry.store.ClickHouseSpanRepository;
import com.tracewayapp.traceway.telemetry.store.ClickHouseTaskRepository;
import com.tracewayapp.traceway.telemetry.store.EndpointRepository;
import com.tracewayapp.traceway.telemetry.store.ExceptionRepository;
import com.tracewayapp.traceway.telemetry.store.LogRecordRepository;
import com.tracewayapp.traceway.telemetry.store.MetricHistogramRepository;
import com.tracewayapp.traceway.telemetry.store.MetricPointRepository;
import com.tracewayapp.traceway.telemetry.store.ProfileRepository;
import com.tracewayapp.traceway.telemetry.store.SessionReasonRepository;
import com.tracewayapp.traceway.telemetry.store.SessionRecordingRepository;
import com.tracewayapp.traceway.telemetry.store.SessionRepository;
import com.tracewayapp.traceway.telemetry.store.SpanRepository;
import com.tracewayapp.traceway.telemetry.store.TaskRepository;
import dagger.Binds;

/** The ingest side of ClickHouse. */
@dagger.Module
public abstract class ClickHouseIngestBindings {
    private ClickHouseIngestBindings() {}

    @Binds
    abstract SpanRepository spanRepository(ClickHouseSpanRepository implementation);

    @Binds
    abstract EndpointRepository endpointRepository(ClickHouseEndpointRepository implementation);

    @Binds
    abstract TaskRepository taskRepository(ClickHouseTaskRepository implementation);

    @Binds
    abstract AiTraceRepository aiTraceRepository(ClickHouseAiTraceRepository implementation);

    @Binds
    abstract ExceptionRepository exceptionRepository(ClickHouseExceptionRepository implementation);

    @Binds
    abstract LogRecordRepository logRecordRepository(ClickHouseLogRecordRepository implementation);

    @Binds
    abstract MetricPointRepository metricPointRepository(ClickHouseMetricPointRepository implementation);

    @Binds
    abstract MetricHistogramRepository metricHistogramRepository(ClickHouseMetricHistogramRepository implementation);

    @Binds
    abstract SessionRepository sessionRepository(ClickHouseSessionRepository implementation);

    @Binds
    abstract SessionRecordingRepository sessionRecordingRepository(ClickHouseSessionRecordingRepository implementation);

    @Binds
    abstract ProfileRepository profileRepository(ClickHouseProfileRepository implementation);

    @Binds
    abstract SessionReasonRepository sessionReasonRepository(ClickHouseSessionReasonRepository implementation);
}
