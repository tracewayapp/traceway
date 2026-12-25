package com.tracewayapp.traceway.dto;

/** Says that it worked, where there is nothing else to say. */
public record SuccessResponse(boolean success) {
    public static final SuccessResponse DONE = new SuccessResponse(true);
}
