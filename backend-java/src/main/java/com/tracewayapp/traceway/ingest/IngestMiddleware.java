package com.tracewayapp.traceway.ingest;

import com.tracewayapp.traceway.app.Stub;
import com.tracewayapp.traceway.http.Handler;

/**
 * The ingest middleware of {@code ingest_prefetch.go}, {@code ingest_admission.go} and
 * {@code use_gzip_decompress.middleware.go}. Not ported yet: each lets the request through. The ingest domain
 * replaces them (body prefetch, the admission gates with their 503 + Retry-After, gzip decoding).
 */
public final class IngestMiddleware {
    private IngestMiddleware() {}

    public static final Handler PREFETCH_REPORT_BODY = Stub.passThrough("PrefetchReportBody");
    public static final Handler PREFETCH_BODY = Stub.passThrough("otelcontrollers.PrefetchBody");
    public static final Handler PREFETCH_METRICS_BODY = Stub.passThrough("otelcontrollers.PrefetchMetricsBody");
    public static final Handler INGEST_ADMISSION = Stub.passThrough("IngestAdmission");
    public static final Handler METRICS_ADMISSION = Stub.passThrough("MetricsAdmission");
    public static final Handler OPAMP_ADMISSION = Stub.passThrough("OpampAdmission");
    public static final Handler UPLOAD_ADMISSION = Stub.passThrough("UploadAdmission");
    public static final Handler USE_GZIP = Stub.passThrough("UseGzip");
}
