package com.tracewayapp.traceway.agentauth.sso;

/** The provider could not be asked, or its answer cannot be used. */
final class SsoException extends Exception {
    SsoException(String message) {
        super(message);
    }

    SsoException(String message, Throwable cause) {
        super(message, cause);
    }
}
