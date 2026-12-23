package com.tracewayapp.traceway.symbolication.sourcemap.js;

/** The bundle is not JavaScript the parser accepts. */
final class JsSyntaxException extends Exception {
    private static final long serialVersionUID = 1L;

    JsSyntaxException(String message) {
        super(message, null, false, false);
    }
}
