package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.authserver.OAuthErrorResponse;
import com.tracewayapp.traceway.services.authserver.OAuthError;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/** The answers of the OAuth endpoints. */
final class OAuthAnswers {
    private OAuthAnswers() {}

    /** Nothing that carries a token or a code may be cached, refusals included (RFC 6749 section 5.1). */
    static <T> ResponseEntity<T> uncached(HttpStatus status, T body) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
                .header(HttpHeaders.PRAGMA, "no-cache").body(body);
    }

    static ResponseEntity<OAuthErrorResponse> refusal(OAuthError error) {
        return uncached(HttpStatus.BAD_REQUEST, new OAuthErrorResponse(error.code()));
    }
}
