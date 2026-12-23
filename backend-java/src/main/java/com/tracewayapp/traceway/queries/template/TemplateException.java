package com.tracewayapp.traceway.queries.template;

/** A template that cannot be parsed or rendered, with the message of Go's text/template. */
public final class TemplateException extends RuntimeException {
    public TemplateException(String message) {
        super(message, null, false, false);
    }
}
