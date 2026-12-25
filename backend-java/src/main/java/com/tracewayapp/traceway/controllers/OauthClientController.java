package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.authserver.OAuthErrorResponse;
import com.tracewayapp.traceway.dto.authserver.RegisterClientRequest;
import com.tracewayapp.traceway.dto.authserver.RegisterClientResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.security.Anyone;
import com.tracewayapp.traceway.services.authserver.AuthorizationFlow;
import com.tracewayapp.traceway.services.authserver.OAuthError;
import com.tracewayapp.traceway.web.error.ApiExceptionHandler;
import com.tracewayapp.traceway.web.limits.MaxBody;
import com.tracewayapp.traceway.web.limits.RateLimited;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Where MCP clients register themselves before their first login. */
@RestController
class OauthClientController {
    private final AuthorizationFlow authorizationFlow;

    OauthClientController(AuthorizationFlow authorizationFlow) {
        this.authorizationFlow = authorizationFlow;
    }

    @PostMapping("/api/oauth/register")
    @Anyone
    @RateLimited(calls = 10)
    @MaxBody(MaxBody.FORM)
    ResponseEntity<RegisterClientResponse> register(@RequestBody RegisterClientRequest request) throws OAuthError {
        return OAuthAnswers.uncached(HttpStatus.CREATED, RegisterClientResponse.of(authorizationFlow.register(request)));
    }

    @ExceptionHandler
    ResponseEntity<OAuthErrorResponse> refused(OAuthError error) {
        return OAuthAnswers.uncached(HttpStatus.BAD_REQUEST, new OAuthErrorResponse(error.code(), error.getMessage()));
    }

    @ExceptionHandler
    ResponseEntity<?> unreadable(HttpMessageNotReadableException error, HttpServletRequest request) {
        ApiException refusal = ApiExceptionHandler.refusal(error);
        return refusal.status() != 400 ? ApiExceptionHandler.answer(refusal, request)
                : refused(new OAuthError(OAuthError.INVALID_CLIENT_METADATA,
                        "body must be a JSON object with client_name and redirect_uris"));
    }
}
