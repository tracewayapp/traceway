package com.tracewayapp.traceway.ingest;

import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Handler;
import com.tracewayapp.traceway.telemetry.store.IngestCounters;

import java.time.Duration;

/** The middleware in front of every ingest handler: read-ahead, admission and decompression. */
public final class IngestMiddleware {
    /** Caps an OTLP body, raw and decompressed. */
    public static final long MAX_OTLP_BYTES = 10 << 20;
    public static final Duration OTLP_IDLE = Duration.ofSeconds(20);
    public static final Duration OTLP_TOTAL = Duration.ofMinutes(2);

    private static final int DEFAULT_REPORT_MB = 64;
    private static final int CPUS = Runtime.getRuntime().availableProcessors();

    private static volatile int slotsPerCpu = 4;
    private static volatile long reportMaxBytes = (long) DEFAULT_REPORT_MB << 20;

    /** Client metrics have a gate of their own, so a flood of phones cannot take slots from backend ingest, or the reverse. */
    private static final class Gates {
        static final Handler INGEST = gate("ingest", EnvNumber.positive("INGEST_MAX_CONCURRENT", Math.max(CPUS * slotsPerCpu, 4)),
                Duration.ofSeconds(EnvNumber.notNegative("INGEST_ADMISSION_WAIT_SECONDS", 5)),
                new AdmissionGate.Rejection("ingest saturated, retry later", "2", IngestCounters::ingestRejected));
        /** A slot costs 64 KB at most and only touches memory, so there are many and none is waited for. */
        static final Handler CLIENT_METRICS = gate("client_metrics",
                EnvNumber.positive("CLIENT_METRICS_MAX_CONCURRENT", Math.max(CPUS * 64, 256)),
                Duration.ZERO, new AdmissionGate.Rejection("metrics ingest is busy", "60"));
        /** A wave of polls must not take slots from ingest. A rejected client keeps its last config, so it may wait a minute. */
        static final Handler OPAMP = gate("opamp", EnvNumber.positive("OPAMP_MAX_CONCURRENT", Math.max(CPUS * 4, 8)),
                Duration.ofSeconds(1), new AdmissionGate.Rejection("remote config is busy, retry later", "60"));
        static final Handler UPLOAD = gate("upload", EnvNumber.positive("UPLOAD_MAX_CONCURRENT", 4),
                Duration.ofSeconds(30), new AdmissionGate.Rejection("upload queue saturated, retry later", "2"));

        private static Handler gate(String name, int capacity, Duration wait, AdmissionGate.Rejection rejection) {
            return new AdmissionGate(name, capacity, AdmissionGate.waitersFor(capacity), wait, rejection);
        }
    }

    public static final Handler PREFETCH_REPORT_BODY = new BodyPrefetch(IngestBody.IDLE, IngestBody.TOTAL, () -> reportMaxBytes);
    public static final Handler PREFETCH_BODY = new BodyPrefetch(OTLP_IDLE, OTLP_TOTAL, () -> MAX_OTLP_BYTES);

    /** Client projects are left alone: their bodies are small and their gate is sized for slow phones already. */
    public static final Handler PREFETCH_METRICS_BODY = c -> {
        if (isClient(c)) {
            c.next();
        } else {
            PREFETCH_BODY.handle(c);
        }
    };

    public static final Handler INGEST_ADMISSION = c -> IngestDrain.run(c, Gates.INGEST);
    public static final Handler METRICS_ADMISSION = c -> IngestDrain.run(c, isClient(c) ? Gates.CLIENT_METRICS : Gates.INGEST);
    public static final Handler OPAMP_ADMISSION = c -> Gates.OPAMP.handle(c);
    public static final Handler UPLOAD_ADMISSION = c -> Gates.UPLOAD.handle(c);
    /** Handlers behind it read the body through {@link IngestBody}. */
    public static final Handler USE_GZIP = IngestBody.limitedTo(() -> reportMaxBytes);

    private IngestMiddleware() {}

    /** How many uploads are processed at once when {@code INGEST_MAX_CONCURRENT} is not set. Call it before the server starts. */
    public static void slotsPerCpu(int slots) {
        slotsPerCpu = slots;
    }

    static void configure(Config config) {
        reportMaxBytes = Config.sizeMB(config.reportMaxBodyMB, DEFAULT_REPORT_MB);
    }

    private static boolean isClient(Ctx c) {
        return ClientSide.is(AuthContext.project(c));
    }
}
