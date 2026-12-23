package com.tracewayapp.traceway.agentauth;

/**
 * A refusal of the authorization server: the {@code error} code of the answer, and a detail where the endpoint gives
 * one. It is flow control ({@code authorization_pending} on every poll), so it carries no stack trace.
 */
final class OAuthError extends Exception {
    static final String AUTHORIZATION_PENDING = "authorization_pending";
    static final String SLOW_DOWN = "slow_down";
    static final String ACCESS_DENIED = "access_denied";
    static final String EXPIRED_TOKEN = "expired_token";
    static final String INVALID_CLIENT = "invalid_client";
    static final String INVALID_GRANT = "invalid_grant";
    static final String INVALID_REQUEST = "invalid_request";
    static final String INVALID_TARGET = "invalid_target";
    static final String INVALID_REDIRECT_URI = "invalid_redirect_uri";
    static final String INVALID_CLIENT_METADATA = "invalid_client_metadata";

    private final String code;

    OAuthError(String code) {
        this(code, code);
    }

    OAuthError(String code, String detail) {
        super(detail, null, false, false);
        this.code = code;
    }

    String code() {
        return code;
    }
}
