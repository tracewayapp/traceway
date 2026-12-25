package com.tracewayapp.traceway.services.oncall;

/** A schedule or policy the user must correct; the message is the answer of a 422. */
public final class InvalidException extends Exception {
    public InvalidException(String message) {
        super(message);
    }
}
