package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.db.ClickHouse;
import java.io.EOFException;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.SocketException;
import java.sql.SQLTransientException;
import java.util.Locale;
import java.util.concurrent.TimeoutException;

/** A failed telemetry write. */
public final class TelemetryWriteException extends RuntimeException {
    public TelemetryWriteException(Throwable cause) {
        super(cause.getMessage(), cause);
    }

    /** Whether a failure is worth retrying, so ingest can answer 503 instead of a terminal 500. */
    public static boolean isTransient(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof ClickHouse.ClickHouseException refused) {
                return refused.transient_();
            }
            if (cause instanceof EOFException || cause instanceof InterruptedIOException || cause instanceof ConnectException
                    || cause instanceof SocketException || cause instanceof TimeoutException
                    || cause instanceof SQLTransientException) {
                return true;
            }
            String message = cause.getMessage() == null ? "" : cause.getMessage().toLowerCase(Locale.ROOT);
            if (message.contains("database is locked") || message.contains("database table is locked") || message.contains("sqlite_busy")) {
                return true;
            }
        }
        return false;
    }
}
