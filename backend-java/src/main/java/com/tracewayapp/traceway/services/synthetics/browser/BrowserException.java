package com.tracewayapp.traceway.services.synthetics.browser;

/** Browser tests cannot run here; the message is the one the operator reads. */
public final class BrowserException extends Exception {
    BrowserException(String message) {
        super(message);
    }

    BrowserException(String message, Throwable cause) {
        super(message, cause);
    }
}
