package com.tracewayapp.traceway.oncall;


/** A schedule or policy the user must correct; the message is the answer of a 422. */
final class InvalidException extends Exception {
    InvalidException(String message) {
        super(message);
    }
}
