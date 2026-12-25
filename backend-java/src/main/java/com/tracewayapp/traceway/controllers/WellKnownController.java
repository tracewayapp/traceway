package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.authserver.AuthorizationServerResponse;
import com.tracewayapp.traceway.dto.authserver.ProtectedResourceResponse;
import com.tracewayapp.traceway.security.Anyone;
import com.tracewayapp.traceway.security.Scopes;
import com.tracewayapp.traceway.services.authserver.Issuer;
import com.tracewayapp.traceway.web.ApiRequest;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Tells OAuth clients where to log in, and which scopes the API and the two MCP servers take. */
@RestController
@RequestMapping("/.well-known")
@Anyone
class WellKnownController {
    private final Issuer issuer;

    WellKnownController(Issuer issuer) {
        this.issuer = issuer;
    }

    @GetMapping("/oauth-authorization-server")
    AuthorizationServerResponse authorizationServer(ApiRequest request) {
        return AuthorizationServerResponse.of(issuer.of(request.origin()));
    }

    @GetMapping("/oauth-protected-resource")
    ProtectedResourceResponse api(ApiRequest request) {
        return resource(request, "", Scopes.READ, Scopes.WRITE);
    }

    @GetMapping("/oauth-protected-resource/mcp")
    ProtectedResourceResponse mcp(ApiRequest request) {
        return resource(request, "/mcp", Scopes.READ);
    }

    @GetMapping("/oauth-protected-resource/mcp/write")
    ProtectedResourceResponse writingMcp(ApiRequest request) {
        return resource(request, "/mcp/write", Scopes.WRITE);
    }

    private ProtectedResourceResponse resource(ApiRequest request, String path, String... scopes) {
        String address = issuer.of(request.origin());
        return new ProtectedResourceResponse(List.of(address), address + path, List.of(scopes));
    }
}
