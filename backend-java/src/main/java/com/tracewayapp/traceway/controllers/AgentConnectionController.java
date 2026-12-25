package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.authserver.AgentConnectionResponse;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.SignedIn;
import com.tracewayapp.traceway.services.authserver.TokenService;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** The agents a user is logged in with. The dashboard's setup card asks until a new login appears. */
@RestController
@SignedIn
class AgentConnectionController {
    private final TokenService tokenService;

    AgentConnectionController(TokenService tokenService) {
        this.tokenService = tokenService;
    }

    @GetMapping("/api/me/agent-connections")
    List<AgentConnectionResponse> list(@CurrentUser int userId) {
        return tokenService.connections(userId).stream().map(AgentConnectionResponse::of).toList();
    }
}
