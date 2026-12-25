package com.tracewayapp.traceway.dto.oncall;

/** Says that a contact method is verified. */
public record VerifiedResponse(boolean verified) {
    public static final VerifiedResponse DONE = new VerifiedResponse(true);
}
