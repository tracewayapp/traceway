package com.tracewayapp.traceway.ingest;

import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.auth.ServiceAuth;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.ingest.client.ClientMetrics;
import com.tracewayapp.traceway.ingest.otlp.LogExport;
import com.tracewayapp.traceway.ingest.otlp.MetricExport;
import com.tracewayapp.traceway.ingest.otlp.TraceExport;
import com.tracewayapp.traceway.ingest.recordings.RecordingUploader;
import com.tracewayapp.traceway.ingest.recordings.RecordingsHandler;
import com.tracewayapp.traceway.ingest.report.ReportHandler;
import com.tracewayapp.traceway.middleware.Cors;
import com.tracewayapp.traceway.profiling.ProfileIngestController;
import com.tracewayapp.traceway.sdkconfig.opamp.OpampController;
import com.tracewayapp.traceway.symbolication.upload.SourceMapController;
import com.tracewayapp.traceway.symbolication.upload.SourceMapFlattening;
import com.tracewayapp.traceway.symbolication.upload.SymbolsController;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

/**
 * The ingest domain. Routes are registered exactly as {@code controllers/routes.go} registers them (same paths, same
 * middleware chains).
 */
@Singleton
public final class IngestModule implements Module {
    private final RecordingUploader recordingUploader;
    private final ClientMetrics clientMetrics;
    private final SourceMapFlattening sourceMapFlattening;
    private final IngestDrain ingestDrain;
    private final IngestMiddleware ingestMiddleware;
    private final IngestMetrics ingestMetrics;
    private final ReportHandler reportHandler;
    private final RecordingsHandler recordingsHandler;
    private final ProfileIngestController profileIngestController;
    private final TraceExport traceExport;
    private final MetricExport metricExport;
    private final LogExport logExport;
    private final OpampController opampController;
    private final ReportHooks reportHooks;
    private final EventAlertsBridge eventAlertsBridge;
    private final ServiceAuth serviceAuth;
    private final SourceMapController sourceMapController;
    private final SymbolsController symbolsController;
    private Thread flattening;

    @Inject
    IngestModule(RecordingUploader recordingUploader, ClientMetrics clientMetrics, SourceMapFlattening sourceMapFlattening,
            IngestDrain ingestDrain, IngestMiddleware ingestMiddleware, IngestMetrics ingestMetrics, ReportHandler reportHandler,
            RecordingsHandler recordingsHandler, ProfileIngestController profileIngestController, TraceExport traceExport,
            MetricExport metricExport, LogExport logExport, OpampController opampController, ReportHooks reportHooks,
            EventAlertsBridge eventAlertsBridge, ServiceAuth serviceAuth, SourceMapController sourceMapController,
            SymbolsController symbolsController) {
        this.recordingUploader = recordingUploader;
        this.clientMetrics = clientMetrics;
        this.sourceMapFlattening = sourceMapFlattening;
        this.ingestDrain = ingestDrain;
        this.ingestMiddleware = ingestMiddleware;
        this.ingestMetrics = ingestMetrics;
        this.reportHandler = reportHandler;
        this.recordingsHandler = recordingsHandler;
        this.profileIngestController = profileIngestController;
        this.traceExport = traceExport;
        this.metricExport = metricExport;
        this.logExport = logExport;
        this.opampController = opampController;
        this.reportHooks = reportHooks;
        this.eventAlertsBridge = eventAlertsBridge;
        this.serviceAuth = serviceAuth;
        this.sourceMapController = sourceMapController;
        this.symbolsController = symbolsController;
    }

    @Override
    public String name() {
        return "ingest";
    }

    @Override
    public void init(App app) {
        reportHooks.register(eventAlertsBridge::onReport);
    }

    @Override
    public void start(App app) {
        recordingUploader.start();
        clientMetrics.pipeline().start();
        flattening = sourceMapFlattening.start();
    }

    /** New uploads are refused first, so nothing arrives behind the buffers that are emptied after. */
    @Override
    public void stop(App app) {
        if (flattening != null) {
            flattening.interrupt();
        }
        ingestDrain.stop();
        Thread lastReport = Thread.ofVirtual().name("last-report").start(() -> reportHooks.ended(app.shutdownTimeLeft()));
        recordingUploader.close();
        try {
            lastReport.join(app.shutdownTimeLeft());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        clientMetrics.pipeline().stop();
    }

    @Override
    public void routes(App app, Router.Group api, Router.Group root) {
        api.options("/report", Cors.CORS_REPORT);
        api.post("/report", Cors.CORS_REPORT, serviceAuth::requireIngestToken, ingestMiddleware.prefetchReportBody, ingestMiddleware::admitIngest, ingestMiddleware.useGzip, ingestMetrics.counted(reportHandler));
        api.options("/recordings", Cors.CORS_REPORT);
        api.post("/recordings", Cors.CORS_REPORT, serviceAuth::requireIngestToken, ingestMiddleware.prefetchReportBody, ingestMiddleware::admitIngest, ingestMiddleware.useGzip, recordingsHandler);
        api.options("/profiles/ingest", Cors.CORS_REPORT);
        api.post("/profiles/ingest", Cors.CORS_REPORT, serviceAuth::requireIngestToken, ingestMiddleware.prefetchReportBody, ingestMiddleware::admitIngest, ingestMiddleware.useGzip, ingestMetrics.counted(profileIngestController::pprof));
        api.options("/otel/v1/traces", Cors.CORS_REPORT);
        api.options("/otel/v1/metrics", Cors.CORS_REPORT);
        api.options("/otel/v1/logs", Cors.CORS_REPORT);
        api.options("/otel/v1development/profiles", Cors.CORS_REPORT);
        api.post("/otel/v1/traces", Cors.CORS_REPORT, serviceAuth::requireIngestToken, ingestMiddleware.prefetchBody, ingestMiddleware::admitIngest, ingestMetrics.counted(traceExport));
        api.post("/otel/v1/metrics", Cors.CORS_REPORT, serviceAuth::requireIngestToken, ingestMiddleware::prefetchMetricsBody, ingestMiddleware::admitMetrics, ingestMetrics.counted(metricExport));
        api.post("/otel/v1/logs", Cors.CORS_REPORT, serviceAuth::requireIngestToken, ingestMiddleware.prefetchBody, ingestMiddleware::admitIngest, ingestMetrics.counted(logExport));
        api.post("/otel/v1development/profiles", Cors.CORS_REPORT, serviceAuth::requireIngestToken, ingestMiddleware.prefetchBody, ingestMiddleware::admitIngest, ingestMetrics.counted(profileIngestController::otlp));
        api.options("/otel/v1/opamp", Cors.OPAMP_CORS);
        api.post("/otel/v1/opamp", Cors.OPAMP_CORS, serviceAuth::requireIngestToken, ingestMiddleware::admitOpamp, opampController::poll);
        api.post("/sourcemaps/upload", serviceAuth::requireUploadToken, ingestMiddleware::admitUpload, sourceMapController::upload);
        api.post("/symbols/upload", serviceAuth::requireUploadToken, ingestMiddleware::admitUpload, symbolsController::upload);
    }
}
