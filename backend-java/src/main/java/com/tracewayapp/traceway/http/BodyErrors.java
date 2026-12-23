package com.tracewayapp.traceway.http;

import java.io.IOException;

/** The request body errors the Go server distinguishes ({@code middleware.BodyReadError}). */
public final class BodyErrors {
    private BodyErrors() {}

    /** Go's {@code *http.MaxBytesError}: the body is longer than the reader's limit. */
    public static final class MaxBytesException extends IOException {
        private final long limit;

        public MaxBytesException(long limit) {
            super("http: request body too large");
            this.limit = limit;
        }

        public long limit() {
            return limit;
        }
    }

    /** Go's {@code ErrBodyTooSlow} / {@code ErrBodyTimedOut}: the client stopped sending or sends too slowly. */
    public static final class BodyTooSlowException extends IOException {
        public BodyTooSlowException(String message) {
            super(message);
        }
    }

    /** The body broke off: the client hung up, or sent a chunk that cannot be read, which Jetty does not tell apart. */
    public static final class BodyCutOffException extends IOException {
        public BodyCutOffException(Throwable cause) {
            super("unexpected EOF", cause);
        }
    }

    /** An HTTP status and the fixed message the Go server answers a body read failure with. */
    public record Rejection(int status, String message) {}

    /** {@code middleware.BodyReadError}: 413 or 408 with a fixed message, or null for any other error. */
    public static Rejection classify(Throwable err) {
        for (Throwable t = err; t != null; t = t.getCause()) {
            if (t instanceof MaxBytesException) {
                return new Rejection(413, "Request body too large");
            }
            if (t instanceof BodyTooSlowException) {
                return new Rejection(408, "Request body arrived too slowly");
            }
        }
        return null;
    }
}
