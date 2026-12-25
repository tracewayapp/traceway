package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.dto.accounts.RegisterResponse;
import com.tracewayapp.traceway.dto.sso.FinishSetupRequest;
import com.tracewayapp.traceway.dto.sso.SignInOptionsResponse;
import com.tracewayapp.traceway.security.Anyone;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.SignedIn;
import com.tracewayapp.traceway.services.sso.SsoService;
import com.tracewayapp.traceway.web.Redirects;
import com.tracewayapp.traceway.web.argument.InstanceAddress;
import com.tracewayapp.traceway.web.limits.RateLimited;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import java.time.Duration;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Signing in through an identity provider, which the browser is sent to and comes back from. */
@RestController
@RequestMapping("/api/auth")
class SsoController {
    private static final String SESSION_COOKIE = SsoService.SESSION_COOKIE;

    private final SsoService ssoService;
    private final boolean secureCookie;

    SsoController(SsoService ssoService, Config config) {
        this.ssoService = ssoService;
        this.secureCookie = config.server().baseUrl().startsWith("https://");
    }

    @GetMapping("/providers")
    @Anyone
    SignInOptionsResponse options() {
        return ssoService.options();
    }

    @GetMapping("/start/{provider}")
    @Anyone
    @RateLimited(calls = 20)
    ResponseEntity<byte[]> start(@PathVariable String provider, @RequestParam(defaultValue = "") String state,
            @CookieValue(name = SESSION_COOKIE, defaultValue = "") String session, HttpServletRequest request,
            HttpServletResponse response) {
        SsoService.Started started = ssoService.start(provider, state, session);
        setSession(response, started.session(), SsoService.SESSION_LIFETIME);
        return Redirects.to(request, HttpStatus.TEMPORARY_REDIRECT, started.location());
    }

    @GetMapping("/callback/{provider}")
    @Anyone
    @RateLimited(calls = 20)
    ResponseEntity<byte[]> callback(@PathVariable String provider, @RequestParam Map<String, String> answer,
            @CookieValue(name = SESSION_COOKIE, defaultValue = "") String session, HttpServletRequest request,
            HttpServletResponse response) {
        SsoService.Finished finished = ssoService.finish(provider, answer, session);
        if (finished.sessionOver()) {
            setSession(response, "", Duration.ZERO);
        }
        return Redirects.to(request, HttpStatus.SEE_OTHER, finished.location());
    }

    private void setSession(HttpServletResponse response, String session, Duration lifetime) {
        String cookie = ResponseCookie.from(SESSION_COOKIE, session).path("/").maxAge(lifetime)
                .httpOnly(true).secure(secureCookie).sameSite("Lax").build().toString();
        // The order of the Go server: Max-Age after Expires and Secure after HttpOnly.
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.replaceFirst("(Max-Age=[^;]*); (Expires=[^;]*)", "$2; $1")
                .replace("; Secure; HttpOnly", "; HttpOnly; Secure"));
    }

    @PostMapping("/finish-setup")
    @SignedIn
    @ResponseStatus(HttpStatus.CREATED)
    RegisterResponse finishSetup(@CurrentUser int userId, @InstanceAddress String backendUrl,
            @Valid @RequestBody FinishSetupRequest request) {
        return ssoService.finishSetup(userId, request.organization(), backendUrl);
    }
}
