package com.tracewayapp.traceway.http;

import org.eclipse.jetty.http.BadMessageException;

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

    /** The connection failed before the body was complete (the client hung up mid-upload). */
    public static final class BodyCutOffException extends IOException {
        public BodyCutOffException(Throwable cause) {
            super(isMalformedChunk(cause) ? "invalid byte in chunk length" : "unexpected EOF", cause);
        }

        /** Jetty reports a connection that ended early and a chunk it cannot read with the same exception. */
        private static boolean isMalformedChunk(Throwable cause) {
            return cause instanceof BadMessageException && !"Early EOF".equals(cause.getMessage())
                    && !"Early EOF".equals(((BadMessageException) cause).getReason());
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
