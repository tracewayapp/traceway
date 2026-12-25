package com.tracewayapp.traceway.services.outbox;

/** A delivery that fails the same way on every retry. */
public final class PermanentException extends Exception {
    public PermanentException(String message) {
        super(message);
    }
}
