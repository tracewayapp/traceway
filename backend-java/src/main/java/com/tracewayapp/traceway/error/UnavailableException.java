package com.tracewayapp.traceway.error;

/**
 * The server cannot do its work right now and may in a moment. The client is asked to send the request again, and the cause is
 * logged and reported like any other failure.
 */
public final class UnavailableException extends RuntimeException {
    public UnavailableException(Throwable cause) {
        super(cause.getMessage(), cause);
    }
}
