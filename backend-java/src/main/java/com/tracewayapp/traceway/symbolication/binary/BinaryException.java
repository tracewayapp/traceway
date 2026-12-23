package com.tracewayapp.traceway.symbolication.binary;

import java.io.IOException;

/** An uploaded symbol file that cannot be read. The messages are the Go server's: uploads answer with them. */
public final class BinaryException extends IOException {
    private static final long serialVersionUID = 1L;

    /** What Go says when there is nothing where data should be, and when it ends too soon. */
    static final String END = "EOF";
    static final String TRUNCATED = "unexpected EOF";

    public BinaryException(String message) {
        super(message);
    }

    /** The exception carries what the user is told; where the parser stood is of no use. */
    @Override
    public synchronized Throwable fillInStackTrace() {
        return this;
    }
}
