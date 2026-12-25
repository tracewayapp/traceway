package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.accounts.HasOrganizationsResponse;
import com.tracewayapp.traceway.dto.accounts.LanguagePreference;
import com.tracewayapp.traceway.dto.accounts.LoginResponse;
import com.tracewayapp.traceway.dto.accounts.PreferencesResponse;
import com.tracewayapp.traceway.dto.accounts.SpanViewerPreference;
import com.tracewayapp.traceway.security.Anyone;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.SignedIn;
import com.tracewayapp.traceway.services.accounts.LoginService;
import com.tracewayapp.traceway.services.accounts.OrganizationService;
import com.tracewayapp.traceway.services.accounts.PreferenceService;
import com.tracewayapp.traceway.web.argument.InstanceAddress;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** What the dashboard asks before and right after somebody signs in, and what they set for themselves. */
@RestController
@RequestMapping("/api")
@SignedIn
class AccountController {
    private final LoginService loginService;
    private final OrganizationService organizationService;
    private final PreferenceService preferenceService;

    AccountController(LoginService loginService, OrganizationService organizationService, PreferenceService preferenceService) {
        this.loginService = loginService;
        this.organizationService = organizationService;
        this.preferenceService = preferenceService;
    }

    @GetMapping("/has-organizations")
    @Anyone
    HasOrganizationsResponse hasOrganizations() {
        return new HasOrganizationsResponse(organizationService.anyExists());
    }

    @GetMapping("/me/login-bundle")
    LoginResponse loginBundle(@CurrentUser int userId, @InstanceAddress String backendUrl) {
        return loginService.current(userId, backendUrl);
    }

    @GetMapping("/me/preferences")
    PreferencesResponse preferences(@CurrentUser int userId) {
        return preferenceService.get(userId);
    }

    @PutMapping("/me/preferences/language")
    LanguagePreference setLanguage(@CurrentUser int userId, @Valid @RequestBody LanguagePreference language) {
        preferenceService.setLanguage(userId, language);
        return language;
    }

    @PutMapping("/me/preferences/span-viewer")
    SpanViewerPreference setSpanViewer(@CurrentUser int userId, @Valid @RequestBody SpanViewerPreference spanViewer) {
        preferenceService.setSpanViewer(userId, spanViewer);
        return spanViewer;
    }
}
