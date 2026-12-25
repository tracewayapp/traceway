package com.tracewayapp.traceway.dto.accounts;

public record RevokedResponse(String status) {
    public static final RevokedResponse DONE = new RevokedResponse("revoked");
}
