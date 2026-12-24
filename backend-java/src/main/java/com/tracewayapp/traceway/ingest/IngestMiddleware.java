package com.tracewayapp.traceway.ingest;

import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Handler;
import com.tracewayapp.traceway.telemetry.store.IngestCounters;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.time.Duration;

/** The middleware in front of every ingest handler: read-ahead, admission and decompression. */
@Singleton
public final class IngestMiddleware {
    /** Caps an OTLP body, raw and decompressed. */
    public static final long MAX_OTLP_BYTES = 10 << 20;
    public static final Duration OTLP_IDLE = Duration.ofSeconds(20);
    public static final Duration OTLP_TOTAL = Duration.ofMinutes(2);

    private static final int DEFAULT_REPORT_MB = 64;
    private static final int CPUS = Runtime.getRuntime().availableProcessors();

    public final Handler prefetchReportBody;
    public final Handler prefetchBody;
    /** Handlers behind it read the body through {@link IngestBody}. */
    public final Handler useGzip;

    private final IngestDrain drain;
    private final Handler ingestGate;
    private final Handler clientMetricsGate;
    private final Handler opampGate;
    private final Handler uploadGate;

    @Inject
    IngestMiddleware(Config config, IngestSlots slots, IngestDrain drain) {
        this.drain = drain;
        long reportMaxBytes = Config.sizeMB(config.reportMaxBodyMB, DEFAULT_REPORT_MB);
        prefetchReportBody = new BodyPrefetch(IngestBody.IDLE, IngestBody.TOTAL, () -> reportMaxBytes);
        prefetchBody = new BodyPrefetch(OTLP_IDLE, OTLP_TOTAL, () -> MAX_OTLP_BYTES);
        useGzip = IngestBody.limitedTo(() -> reportMaxBytes);
        ingestGate = gate("ingest", EnvNumber.positive("INGEST_MAX_CONCURRENT", Math.max(CPUS * slots.perCpu(), 4)),
                Duration.ofSeconds(EnvNumber.notNegative("INGEST_ADMISSION_WAIT_SECONDS", 5)),
                new AdmissionGate.Rejection("ingest saturated, retry later", "2", IngestCounters::ingestRejected));
        // A slot costs 64 KB at most and only touches memory, so there are many and none is waited for.
        clientMetricsGate = gate("client_metrics", EnvNumber.positive("CLIENT_METRICS_MAX_CONCURRENT", Math.max(CPUS * 64, 256)),
                Duration.ZERO, new AdmissionGate.Rejection("metrics ingest is busy", "60"));
        // A wave of polls must not take slots from ingest. A rejected client keeps its last config, so it may wait a minute.
        opampGate = gate("opamp", EnvNumber.positive("OPAMP_MAX_CONCURRENT", Math.max(CPUS * 4, 8)),
                Duration.ofSeconds(1), new AdmissionGate.Rejection("remote config is busy, retry later", "60"));
        uploadGate = gate("upload", EnvNumber.positive("UPLOAD_MAX_CONCURRENT", 4),
                Duration.ofSeconds(30), new AdmissionGate.Rejection("upload queue saturated, retry later", "2"));
    }

    private static Handler gate(String name, int capacity, Duration wait, AdmissionGate.Rejection rejection) {
        return new AdmissionGate(name, capacity, AdmissionGate.waitersFor(capacity), wait, rejection);
    }

    /** Client projects are left alone: their bodies are small and their gate is sized for slow phones already. */
    public void prefetchMetricsBody(Ctx c) throws Exception {
        if (isClient(c)) {
            c.next();
        } else {
            prefetchBody.handle(c);
        }
    }

    public void admitIngest(Ctx c) throws Exception {
        drain.run(c, ingestGate);
    }

    /** Client metrics have a gate of their own, so a flood of phones cannot take slots from backend ingest, or the reverse. */
    public void admitMetrics(Ctx c) throws Exception {
        drain.run(c, isClient(c) ? clientMetricsGate : ingestGate);
    }

    public void admitOpamp(Ctx c) throws Exception {
        opampGate.handle(c);
    }

    public void admitUpload(Ctx c) throws Exception {
        uploadGate.handle(c);
    }

    private static boolean isClient(Ctx c) {
        return ClientSide.is(AuthContext.project(c));
    }
}
