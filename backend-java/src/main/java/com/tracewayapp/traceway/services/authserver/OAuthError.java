package com.tracewayapp.traceway.services.authserver;

/**
 * A refusal of the authorization server: the {@code error} code of the answer, and a detail where the endpoint gives
 * one. It is flow control ({@code authorization_pending} on every poll), so it carries no stack trace.
 */
public final class OAuthError extends Exception {
    public static final String AUTHORIZATION_PENDING = "authorization_pending";
    public static final String SLOW_DOWN = "slow_down";
    public static final String ACCESS_DENIED = "access_denied";
    public static final String EXPIRED_TOKEN = "expired_token";
    public static final String INVALID_CLIENT = "invalid_client";
    public static final String INVALID_GRANT = "invalid_grant";
    public static final String INVALID_REQUEST = "invalid_request";
    public static final String INVALID_TARGET = "invalid_target";
    public static final String INVALID_REDIRECT_URI = "invalid_redirect_uri";
    public static final String UNSUPPORTED_GRANT_TYPE = "unsupported_grant_type";
    public static final String INVALID_CLIENT_METADATA = "invalid_client_metadata";

    private final String code;

    public OAuthError(String code) {
        this(code, code);
    }

    public OAuthError(String code, String detail) {
        super(detail, null, false, false);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
