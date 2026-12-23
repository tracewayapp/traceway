package com.tracewayapp.traceway.ingest.otlp;

import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.telemetry.store.TelemetryWriteException;

/** Times the stages of an export and answers one that could not be stored. */
final class Storing {
    private long started = System.nanoTime();

    /** Milliseconds since the previous call, or since this was created. */
    double lapMillis() {
        long now = System.nanoTime();
        double millis = (now - started) / 1000 / 1000.0;
        started = now;
        return millis;
    }

    /** 503 asks the exporter to send the batch again, which only helps when the failure may pass. */
    static void abort(Ctx c, String stage, Throwable error) {
        int status = 500;
        if (TelemetryWriteException.isTransient(error)) {
            status = 503;
            c.header("Retry-After", "2");
        }
        c.abortWithError(status, new IllegalStateException("error inserting OTEL " + stage + ": " + error.getMessage(), error));
    }
}
