package com.tracewayapp.traceway.dto;

/** Says that what the path names is gone. */
public record DeletedResponse(boolean deleted) {
    public static final DeletedResponse DONE = new DeletedResponse(true);
}
