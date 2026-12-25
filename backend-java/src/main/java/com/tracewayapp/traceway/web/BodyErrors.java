package com.tracewayapp.traceway.web;

import java.io.IOException;

/** What can go wrong while a request body is read. */
public final class BodyErrors {
    private BodyErrors() {}

    /** The body is longer than it may be. */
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

    /** The client stopped sending or sends too slowly. */
    public static final class BodyTooSlowException extends IOException {
        public BodyTooSlowException(String message) {
            super(message);
        }
    }

    /** The body broke off: the client hung up, or sent a chunk that cannot be read. */
    public static final class BodyCutOffException extends IOException {
        public BodyCutOffException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** An HTTP status and the fixed message that answers such a failure. */
    public record Rejection(int status, String message) {}

    /** 413 or 408 with a fixed message, or null for any other error. */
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
