package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.accounts.CreateTokenRequest;
import com.tracewayapp.traceway.dto.accounts.CreatedTokenResponse;
import com.tracewayapp.traceway.dto.accounts.PersonalAccessTokenResponse;
import com.tracewayapp.traceway.dto.accounts.RevokedResponse;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.BearerIdentity;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.SignedIn;
import com.tracewayapp.traceway.services.accounts.PersonalAccessTokenService;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** The personal access tokens of the signed-in user. */
@RestController
@RequestMapping("/api/personal-access-tokens")
@SignedIn
class PersonalAccessTokenController {
    private final PersonalAccessTokenService personalAccessTokenService;

    PersonalAccessTokenController(PersonalAccessTokenService personalAccessTokenService) {
        this.personalAccessTokenService = personalAccessTokenService;
    }

    @GetMapping
    @AgentAccess
    List<PersonalAccessTokenResponse> list(@CurrentUser int userId) {
        return personalAccessTokenService.list(userId).stream().map(PersonalAccessTokenResponse::of).toList();
    }

    @PostMapping
    @AgentAccess(write = true)
    @ResponseStatus(HttpStatus.CREATED)
    CreatedTokenResponse create(@CurrentUser BearerIdentity caller, @RequestBody CreateTokenRequest request) {
        return personalAccessTokenService.create(caller, request);
    }

    @DeleteMapping("/{id}")
    RevokedResponse revoke(@CurrentUser int userId, @PathVariable String id) {
        personalAccessTokenService.revoke(userId, id);
        return RevokedResponse.DONE;
    }
}
