package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.authserver.ApproveAuthorizationRequest;
import com.tracewayapp.traceway.dto.authserver.DenyAuthorizationRequest;
import com.tracewayapp.traceway.dto.authserver.OAuthClientResponse;
import com.tracewayapp.traceway.dto.authserver.OAuthErrorResponse;
import com.tracewayapp.traceway.dto.authserver.RedirectResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.SignedIn;
import com.tracewayapp.traceway.services.authserver.AuthorizationFlow;
import com.tracewayapp.traceway.services.authserver.OAuthError;
import com.tracewayapp.traceway.web.ApiRequest;
import com.tracewayapp.traceway.web.error.ApiExceptionHandler;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** What the consent page calls when a client sends a user there to agree to its access. */
@RestController
@RequestMapping("/api/oauth")
@SignedIn
class OauthAuthorizeController {
    private final AuthorizationFlow authorizationFlow;

    OauthAuthorizeController(AuthorizationFlow authorizationFlow) {
        this.authorizationFlow = authorizationFlow;
    }

    @GetMapping("/client")
    OAuthClientResponse client(@CurrentUser int userId, @RequestParam(name = "client_id", defaultValue = "") String clientId) {
        return authorizationFlow.lookup(clientId, userId);
    }

    @PostMapping("/approve")
    RedirectResponse approve(@CurrentUser int userId, @RequestBody ApproveAuthorizationRequest decision, ApiRequest request)
            throws OAuthError {
        return new RedirectResponse(authorizationFlow.approve(userId, decision, request.origin()));
    }

    @PostMapping("/deny")
    RedirectResponse deny(@RequestBody DenyAuthorizationRequest decision) throws OAuthError {
        return new RedirectResponse(authorizationFlow.deny(decision));
    }

    @ExceptionHandler
    ResponseEntity<OAuthErrorResponse> refused(OAuthError error) {
        return ResponseEntity.badRequest().body(new OAuthErrorResponse(error.code()));
    }

    @ExceptionHandler
    ResponseEntity<?> unreadable(HttpMessageNotReadableException error, HttpServletRequest request) {
        ApiException refusal = ApiExceptionHandler.refusal(error);
        return refusal.status() != 400 ? ApiExceptionHandler.answer(refusal, request)
                : refused(new OAuthError(OAuthError.INVALID_REQUEST));
    }
}
