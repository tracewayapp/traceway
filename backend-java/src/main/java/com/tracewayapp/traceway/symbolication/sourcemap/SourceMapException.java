package com.tracewayapp.traceway.symbolication.sourcemap;

import java.io.IOException;

/** An uploaded source map that cannot be read. */
public final class SourceMapException extends IOException {
    private static final long serialVersionUID = 1L;

    SourceMapException(String message) {
        super(message);
    }

    SourceMapException(String message, Throwable cause) {
        super(message, cause);
    }
}
