package com.tracewayapp.traceway.ingest;

import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.app.Stub;
import com.tracewayapp.traceway.auth.ServiceAuth;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.middleware.Cors;
import com.tracewayapp.traceway.sdkconfig.CaptureProgressRecorder;
import com.tracewayapp.traceway.sdkconfig.SdkConfigCache;
import com.tracewayapp.traceway.sdkconfig.opamp.OpampController;

/**
 * The ingest domain. Routes are registered exactly as {@code controllers/routes.go} registers them (same paths, same
 * middleware chains); {@code Stub.todo} marks a handler not ported yet.
 */
public final class IngestModule implements Module {
    @Override
    public String name() {
        return "ingest";
    }

    @Override
    public void routes(App app, Router.Group api, Router.Group root) {
        OpampController opamp = new OpampController(SdkConfigCache.SHARED, CaptureProgressRecorder.SHARED,
                app.config().opampHeartbeatSeconds());
        api.options("/report", Cors.CORS_REPORT);
        api.post("/report", Cors.CORS_REPORT, ServiceAuth.USE_CLIENT_AUTH, IngestMiddleware.PREFETCH_REPORT_BODY, IngestMiddleware.INGEST_ADMISSION, IngestMiddleware.USE_GZIP, Stub.todo("clientcontrollers.ClientController.Report"));
        api.options("/recordings", Cors.CORS_REPORT);
        api.post("/recordings", Cors.CORS_REPORT, ServiceAuth.USE_CLIENT_AUTH, IngestMiddleware.PREFETCH_REPORT_BODY, IngestMiddleware.INGEST_ADMISSION, IngestMiddleware.USE_GZIP, Stub.todo("clientcontrollers.RecordingsController.Ingest"));
        api.options("/profiles/ingest", Cors.CORS_REPORT);
        api.post("/profiles/ingest", Cors.CORS_REPORT, ServiceAuth.USE_CLIENT_AUTH, IngestMiddleware.PREFETCH_REPORT_BODY, IngestMiddleware.INGEST_ADMISSION, IngestMiddleware.USE_GZIP, Stub.todo("clientcontrollers.ProfileIngestController.Ingest"));
        api.options("/otel/v1/traces", Cors.CORS_REPORT);
        api.options("/otel/v1/metrics", Cors.CORS_REPORT);
        api.options("/otel/v1/logs", Cors.CORS_REPORT);
        api.options("/otel/v1development/profiles", Cors.CORS_REPORT);
        api.post("/otel/v1/traces", Cors.CORS_REPORT, ServiceAuth.USE_CLIENT_AUTH, IngestMiddleware.PREFETCH_BODY, IngestMiddleware.INGEST_ADMISSION, Stub.todo("otelcontrollers.OtelController.ExportTraces"));
        api.post("/otel/v1/metrics", Cors.CORS_REPORT, ServiceAuth.USE_CLIENT_AUTH, IngestMiddleware.PREFETCH_METRICS_BODY, IngestMiddleware.METRICS_ADMISSION, Stub.todo("otelcontrollers.OtelController.ExportMetrics"));
        api.post("/otel/v1/logs", Cors.CORS_REPORT, ServiceAuth.USE_CLIENT_AUTH, IngestMiddleware.PREFETCH_BODY, IngestMiddleware.INGEST_ADMISSION, Stub.todo("otelcontrollers.OtelController.ExportLogs"));
        api.post("/otel/v1development/profiles", Cors.CORS_REPORT, ServiceAuth.USE_CLIENT_AUTH, IngestMiddleware.PREFETCH_BODY, IngestMiddleware.INGEST_ADMISSION, Stub.todo("otelcontrollers.OtelController.ExportProfiles"));
        api.options("/otel/v1/opamp", Cors.OPAMP_CORS);
        api.post("/otel/v1/opamp", Cors.OPAMP_CORS, ServiceAuth.USE_CLIENT_AUTH, IngestMiddleware.OPAMP_ADMISSION, opamp::poll);
        api.post("/sourcemaps/upload", ServiceAuth.USE_SOURCE_MAP_AUTH, IngestMiddleware.UPLOAD_ADMISSION, Stub.todo("SourceMapController.Upload"));
        api.post("/symbols/upload", ServiceAuth.USE_SOURCE_MAP_AUTH, IngestMiddleware.UPLOAD_ADMISSION, Stub.todo("SymbolsController.Upload"));
    }
}
