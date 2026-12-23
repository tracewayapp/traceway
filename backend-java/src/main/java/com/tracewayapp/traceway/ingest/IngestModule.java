package com.tracewayapp.traceway.ingest;

import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.auth.ServiceAuth;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.ingest.client.ClientMetrics;
import com.tracewayapp.traceway.ingest.client.GuardEntryRepository;
import com.tracewayapp.traceway.ingest.client.SqlGuardEntryRepository;
import com.tracewayapp.traceway.ingest.otlp.LogExport;
import com.tracewayapp.traceway.ingest.otlp.MetricExport;
import com.tracewayapp.traceway.ingest.otlp.TraceExport;
import com.tracewayapp.traceway.ingest.recordings.RecordingUploader;
import com.tracewayapp.traceway.ingest.recordings.RecordingsHandler;
import com.tracewayapp.traceway.ingest.registry.MetricRegistryRepository;
import com.tracewayapp.traceway.ingest.registry.SqlMetricRegistryRepository;
import com.tracewayapp.traceway.ingest.report.ReportHandler;
import com.tracewayapp.traceway.middleware.Cors;
import com.tracewayapp.traceway.profiling.ProfileArchive;
import com.tracewayapp.traceway.profiling.ProfileIngestController;
import com.tracewayapp.traceway.sdkconfig.CaptureProgressRecorder;
import com.tracewayapp.traceway.sdkconfig.SdkConfigCache;
import com.tracewayapp.traceway.sdkconfig.opamp.OpampController;
import com.tracewayapp.traceway.symbolication.upload.SourceMapController;
import com.tracewayapp.traceway.symbolication.upload.SourceMapFlattening;
import com.tracewayapp.traceway.symbolication.upload.SourceMapRepository;
import com.tracewayapp.traceway.symbolication.upload.SqlSourceMapRepository;
import com.tracewayapp.traceway.symbolication.upload.SymbolsController;
import com.tracewayapp.traceway.telemetry.store.AiTraceRepository;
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
import com.tracewayapp.traceway.telemetry.store.SqliteAiTraceRepository;
import com.tracewayapp.traceway.telemetry.store.SqliteEndpointRepository;
import com.tracewayapp.traceway.telemetry.store.SqliteExceptionRepository;
import com.tracewayapp.traceway.telemetry.store.SqliteLogRecordRepository;
import com.tracewayapp.traceway.telemetry.store.SqliteMetricHistogramRepository;
import com.tracewayapp.traceway.telemetry.store.SqliteMetricPointRepository;
import com.tracewayapp.traceway.telemetry.store.SqliteProfileRepository;
import com.tracewayapp.traceway.telemetry.store.SqliteSessionReasonRepository;
import com.tracewayapp.traceway.telemetry.store.SqliteSessionRecordingRepository;
import com.tracewayapp.traceway.telemetry.store.SqliteSessionRepository;
import com.tracewayapp.traceway.telemetry.store.SqliteSpanRepository;
import com.tracewayapp.traceway.telemetry.store.SqliteTaskRepository;
import com.tracewayapp.traceway.telemetry.store.TaskRepository;

/**
 * The ingest domain. Routes are registered exactly as {@code controllers/routes.go} registers them (same paths, same
 * middleware chains); {@code Stub.todo} marks a handler not ported yet.
 */
public final class IngestModule implements Module {
    private Thread flattening;

    @Override
    public String name() {
        return "ingest";
    }

    @Override
    public void init(App app) {
        IngestMiddleware.configure(app.config());
        Repositories.register(MetricRegistryRepository.class, new SqlMetricRegistryRepository());
        Repositories.register(GuardEntryRepository.class, new SqlGuardEntryRepository());
        Repositories.register(SourceMapRepository.class, new SqlSourceMapRepository());
        switch (Db.storage()) {
            case SQLITE -> registerSqlite();
            case PGCH -> registerClickHouse();
            case DUCKDB -> { }
        }
        ReportHooks.register(EventAlertsBridge::onReport);
    }

    private static void registerSqlite() {
        Repositories.register(SpanRepository.class, new SqliteSpanRepository());
        Repositories.register(EndpointRepository.class, new SqliteEndpointRepository());
        Repositories.register(TaskRepository.class, new SqliteTaskRepository());
        Repositories.register(AiTraceRepository.class, new SqliteAiTraceRepository());
        Repositories.register(ExceptionRepository.class, new SqliteExceptionRepository());
        Repositories.register(LogRecordRepository.class, new SqliteLogRecordRepository());
        Repositories.register(MetricPointRepository.class, new SqliteMetricPointRepository());
        Repositories.register(MetricHistogramRepository.class, new SqliteMetricHistogramRepository());
        Repositories.register(SessionRepository.class, new SqliteSessionRepository());
        Repositories.register(SessionRecordingRepository.class, new SqliteSessionRecordingRepository());
        Repositories.register(ProfileRepository.class, new SqliteProfileRepository());
        Repositories.register(SessionReasonRepository.class, new SqliteSessionReasonRepository());
    }

    private static void registerClickHouse() {
        Repositories.register(SpanRepository.class, new ClickHouseSpanRepository());
        Repositories.register(EndpointRepository.class, new ClickHouseEndpointRepository());
        Repositories.register(TaskRepository.class, new ClickHouseTaskRepository());
        Repositories.register(AiTraceRepository.class, new ClickHouseAiTraceRepository());
        Repositories.register(ExceptionRepository.class, new ClickHouseExceptionRepository());
        Repositories.register(LogRecordRepository.class, new ClickHouseLogRecordRepository());
        Repositories.register(MetricPointRepository.class, new ClickHouseMetricPointRepository());
        Repositories.register(MetricHistogramRepository.class, new ClickHouseMetricHistogramRepository());
        Repositories.register(SessionRepository.class, new ClickHouseSessionRepository());
        Repositories.register(SessionRecordingRepository.class, new ClickHouseSessionRecordingRepository());
        Repositories.register(ProfileRepository.class, new ClickHouseProfileRepository());
        Repositories.register(SessionReasonRepository.class, new ClickHouseSessionReasonRepository());
    }

    @Override
    public void start(App app) {
        RecordingUploader.start(app.config());
        ClientMetrics.pipeline().start();
        flattening = SourceMapFlattening.start();
    }

    /** New uploads are refused first, so nothing arrives behind the buffers that are emptied after. */
    @Override
    public void stop(App app) {
        if (flattening != null) {
            flattening.interrupt();
        }
        IngestDrain.stop();
        RecordingUploader.drain();
        ClientMetrics.pipeline().stop();
    }

    @Override
    public void routes(App app, Router.Group api, Router.Group root) {
        OpampController opamp = new OpampController(SdkConfigCache.SHARED, CaptureProgressRecorder.SHARED,
                app.config().opampHeartbeatSeconds());
        ProfileIngestController profiles = new ProfileIngestController(new ProfileArchive(app.config().profileArchiveRaw));
        api.options("/report", Cors.CORS_REPORT);
        api.post("/report", Cors.CORS_REPORT, ServiceAuth.USE_CLIENT_AUTH, IngestMiddleware.PREFETCH_REPORT_BODY, IngestMiddleware.INGEST_ADMISSION, IngestMiddleware.USE_GZIP, IngestMetrics.counted(new ReportHandler()));
        api.options("/recordings", Cors.CORS_REPORT);
        api.post("/recordings", Cors.CORS_REPORT, ServiceAuth.USE_CLIENT_AUTH, IngestMiddleware.PREFETCH_REPORT_BODY, IngestMiddleware.INGEST_ADMISSION, IngestMiddleware.USE_GZIP, new RecordingsHandler());
        api.options("/profiles/ingest", Cors.CORS_REPORT);
        api.post("/profiles/ingest", Cors.CORS_REPORT, ServiceAuth.USE_CLIENT_AUTH, IngestMiddleware.PREFETCH_REPORT_BODY, IngestMiddleware.INGEST_ADMISSION, IngestMiddleware.USE_GZIP, IngestMetrics.counted(profiles::pprof));
        api.options("/otel/v1/traces", Cors.CORS_REPORT);
        api.options("/otel/v1/metrics", Cors.CORS_REPORT);
        api.options("/otel/v1/logs", Cors.CORS_REPORT);
        api.options("/otel/v1development/profiles", Cors.CORS_REPORT);
        api.post("/otel/v1/traces", Cors.CORS_REPORT, ServiceAuth.USE_CLIENT_AUTH, IngestMiddleware.PREFETCH_BODY, IngestMiddleware.INGEST_ADMISSION, IngestMetrics.counted(new TraceExport()));
        api.post("/otel/v1/metrics", Cors.CORS_REPORT, ServiceAuth.USE_CLIENT_AUTH, IngestMiddleware.PREFETCH_METRICS_BODY, IngestMiddleware.METRICS_ADMISSION, IngestMetrics.counted(new MetricExport()));
        api.post("/otel/v1/logs", Cors.CORS_REPORT, ServiceAuth.USE_CLIENT_AUTH, IngestMiddleware.PREFETCH_BODY, IngestMiddleware.INGEST_ADMISSION, IngestMetrics.counted(new LogExport()));
        api.post("/otel/v1development/profiles", Cors.CORS_REPORT, ServiceAuth.USE_CLIENT_AUTH, IngestMiddleware.PREFETCH_BODY, IngestMiddleware.INGEST_ADMISSION, IngestMetrics.counted(profiles::otlp));
        api.options("/otel/v1/opamp", Cors.OPAMP_CORS);
        api.post("/otel/v1/opamp", Cors.OPAMP_CORS, ServiceAuth.USE_CLIENT_AUTH, IngestMiddleware.OPAMP_ADMISSION, opamp::poll);
        api.post("/sourcemaps/upload", ServiceAuth.USE_SOURCE_MAP_AUTH, IngestMiddleware.UPLOAD_ADMISSION, SourceMapController::upload);
        api.post("/symbols/upload", ServiceAuth.USE_SOURCE_MAP_AUTH, IngestMiddleware.UPLOAD_ADMISSION, SymbolsController::upload);
    }
}
