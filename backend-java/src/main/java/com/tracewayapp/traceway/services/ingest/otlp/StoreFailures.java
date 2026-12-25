package com.tracewayapp.traceway.services.ingest.otlp;

import com.tracewayapp.traceway.error.UnavailableException;
import com.tracewayapp.traceway.repositories.telemetry.TelemetryWriteException;

/** What becomes of an export of which some rows were not stored. */
final class StoreFailures {
    private StoreFailures() {}

    /** @param rows what they are, for the log */
    static void storing(String rows, Runnable insert) {
        try {
            insert.run();
        } catch (RuntimeException e) {
            throw of(rows, e);
        }
    }

    /** The exporter is asked to send the batch again only when the failure may pass. */
    static RuntimeException of(String rows, Throwable error) {
        var failure = new IllegalStateException("error inserting OTEL " + rows + ": " + error.getMessage(), error);
        return TelemetryWriteException.isTransient(error) ? new UnavailableException(failure) : failure;
    }
}
