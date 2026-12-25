package com.tracewayapp.traceway.services.profiling.pprof;

import java.io.IOException;

/** Bytes that are no usable pprof profile. The message is the one google/pprof gives. */
public class PprofException extends IOException {
    PprofException(String message) {
        super(message);
    }

    PprofException(String message, Throwable cause) {
        super(message, cause);
    }

    /** This reader does not know the format; another one may. */
    static final class UnrecognizedException extends PprofException {
        UnrecognizedException() {
            super("unrecognized profile format");
        }
    }
}
