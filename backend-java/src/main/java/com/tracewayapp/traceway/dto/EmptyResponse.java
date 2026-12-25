package com.tracewayapp.traceway.dto;

/** Says that it worked with {@code {}}. */
public record EmptyResponse() {
    public static final EmptyResponse DONE = new EmptyResponse();
}
