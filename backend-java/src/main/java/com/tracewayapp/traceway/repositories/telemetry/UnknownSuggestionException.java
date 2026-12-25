package com.tracewayapp.traceway.repositories.telemetry;

/** Suggestions were asked for something the rows of the list do not have. */
public class UnknownSuggestionException extends RuntimeException {
    public UnknownSuggestionException() {
        super("nothing to suggest for this field or key");
    }
}
