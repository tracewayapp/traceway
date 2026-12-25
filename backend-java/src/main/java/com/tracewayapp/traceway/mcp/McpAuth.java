package com.tracewayapp.traceway.mcp;

import com.tracewayapp.traceway.mcp.protocol.HttpRefusal;
import com.tracewayapp.traceway.mcp.protocol.McpClient;
import com.tracewayapp.traceway.security.Authentication;
import com.tracewayapp.traceway.security.BearerIdentity;
import com.tracewayapp.traceway.security.Scopes;
import com.tracewayapp.traceway.services.authserver.Issuer;
import com.tracewayapp.traceway.web.ApiRequest;
import java.time.Instant;
import java.util.Optional;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;

/**
 * Who may use the MCP servers. A refusal tells the client where to read how to sign in (RFC 9728), which is how MCP clients
 * find the login. The write server also needs an agent credential with the write scope: a dashboard session would pass by
 * the agent gate of the API behind the tools.
 */
@Component
public class McpAuth {
    private final Issuer issuer;
    private final Authentication authentication;

    McpAuth(Issuer issuer, Authentication authentication) {
        this.issuer = issuer;
        this.authentication = authentication;
    }

    /** @param path of the server without a slash at the end, which its metadata is published under */
    public McpClient require(ApiRequest request, String path, boolean write) throws HttpRefusal {
        String instanceUrl = issuer.of(request.origin());
        String metadata = instanceUrl + "/.well-known/oauth-protected-resource" + path;
        String[] credential = request.header(HttpHeaders.AUTHORIZATION).trim().split("\\s+");
        if (credential.length != 2 || !credential[0].equalsIgnoreCase("bearer")) {
            throw refusal(401, "no bearer token", "", metadata, write);
        }
        Optional<BearerIdentity> identity;
        try {
            identity = authentication.identify(credential[1]);
        } catch (RuntimeException e) {
            request.failed(e);
            throw HttpRefusal.text(500, e.getMessage());
        }
        if (identity.isEmpty()) {
            throw refusal(401, "invalid token", "invalid_token", metadata, write);
        }
        Instant expires = identity.get().expires();
        if (expires != null && expires.isBefore(Instant.now())) {
            throw refusal(401, "token expired", "invalid_token", metadata, write);
        }
        if (write && !identity.get().hasAgentWriteScope()) {
            throw refusal(403, "insufficient scope", "insufficient_scope", metadata, write);
        }
        return new McpClient(identity.get().userId(), credential[1], instanceUrl);
    }

    private static HttpRefusal refusal(int status, String message, String error, String metadata, boolean write) {
        return HttpRefusal.challenge(status, message, "Bearer " + (error.isEmpty() ? "" : "error=\"" + error + "\", ")
                + "resource_metadata=\"" + metadata + "\"" + (write ? ", scope=\"" + Scopes.WRITE + "\"" : ""));
    }
}
