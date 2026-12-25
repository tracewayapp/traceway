package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.StatusResponse;
import com.tracewayapp.traceway.dto.authserver.OAuthErrorResponse;
import com.tracewayapp.traceway.dto.authserver.TokenRequest;
import com.tracewayapp.traceway.dto.authserver.TokenResponse;
import com.tracewayapp.traceway.error.TooManyRequestsException;
import com.tracewayapp.traceway.security.Anyone;
import com.tracewayapp.traceway.services.authserver.OAuthError;
import com.tracewayapp.traceway.services.authserver.TokenService;
import com.tracewayapp.traceway.web.ApiRequest;
import com.tracewayapp.traceway.web.argument.OAuthParameters;
import com.tracewayapp.traceway.web.argument.OAuthParametersResolver;
import com.tracewayapp.traceway.web.error.ApiExceptionHandler;
import com.tracewayapp.traceway.web.limits.MaxBody;
import com.tracewayapp.traceway.web.limits.RateLimited;
import java.io.IOException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** Where clients get their tokens, renew them and give them back. What they present is their credential. */
@RestController
@Anyone
@MaxBody(MaxBody.FORM)
class TokenController {
    private final TokenService tokenService;

    TokenController(TokenService tokenService) {
        this.tokenService = tokenService;
    }

    /** Under both paths for every grant, and with one limit for the two. */
    @PostMapping({"/api/auth/token", "/api/auth/device/token"})
    @RateLimited(calls = 60)
    ResponseEntity<TokenResponse> token(@OAuthParameters TokenRequest parameters, ApiRequest request) throws OAuthError {
        return OAuthAnswers.uncached(HttpStatus.OK, TokenResponse.of(tokenService.grant(parameters, request.origin())));
    }

    @ExceptionHandler
    ResponseEntity<OAuthErrorResponse> refused(OAuthError error) {
        return OAuthAnswers.refusal(error);
    }

    /**
     * RFC 8628 has a word for a client that polls too often. Any other gets the 429, because it would take a 400 that it does
     * not know as final.
     */
    @ExceptionHandler
    ResponseEntity<?> tooOften(TooManyRequestsException refusal, ApiRequest request) {
        return pollsForDevice(request) ? ResponseEntity.badRequest().body(new OAuthErrorResponse(OAuthError.SLOW_DOWN))
                : ApiExceptionHandler.answer(refusal, request);
    }

    private static boolean pollsForDevice(ApiRequest request) {
        try {
            return OAuthParametersResolver.read(request).filter(TokenRequest::pollsForDevice).isPresent();
        } catch (IOException e) {
            return false;
        }
    }

    /** Never tells whether the token was one. */
    @PostMapping("/api/auth/logout")
    @RateLimited(calls = 20)
    StatusResponse logout(@OAuthParameters(required = false) TokenRequest parameters) {
        tokenService.revoke(parameters.refreshToken());
        return new StatusResponse("ok");
    }
}
