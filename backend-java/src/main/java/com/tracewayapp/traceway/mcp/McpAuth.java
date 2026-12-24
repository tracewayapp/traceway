package com.tracewayapp.traceway.mcp;

import com.tracewayapp.traceway.agentauth.Issuer;
import com.tracewayapp.traceway.auth.AppAuth;
import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.auth.BearerIdentity;
import com.tracewayapp.traceway.auth.Scopes;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.Handler;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * The MCP mounts' authentication: go-sdk's {@code auth.RequireBearerToken} over {@code middleware.AuthenticateBearer},
 * with the RFC 9728 {@code resource_metadata} challenge. {@code /mcp/write} also needs an agent write scope.
 */
@Singleton
public final class McpAuth {
    private final Issuer issuer;
    private final AppAuth appAuth;

    @Inject
    McpAuth(Issuer issuer, AppAuth appAuth) {
        this.issuer = issuer;
        this.appAuth = appAuth;
    }

    public Handler requireBearer(String path, boolean write) {
        return c -> {
            String metadata = issuer.baseUrl(c) + "/.well-known/oauth-protected-resource" + path;
            String[] fields = c.header("Authorization").trim().split("\\s+");
            if (fields.length != 2 || !fields[0].equalsIgnoreCase("bearer")) {
                reject(c, 401, "no bearer token", "", metadata, write);
                return;
            }
            BearerIdentity identity;
            try {
                identity = appAuth.authenticateBearer(fields[1]);
            } catch (RuntimeException e) {
                reject(c, 500, e.getMessage(), "", metadata, write);
                return;
            }
            if (identity == null) {
                reject(c, 401, "invalid token", "invalid_token", metadata, write);
                return;
            }
            if (identity.expires() != null && identity.expires().isBefore(Instant.now())) {
                reject(c, 401, "token expired", "invalid_token", metadata, write);
                return;
            }
            if (write && !identity.hasAgentWriteScope()) {
                reject(c, 403, "insufficient scope", "insufficient_scope", metadata, write);
                return;
            }
            c.set(AuthContext.USER_ID, identity.userId());
            c.set(AuthContext.USER_EMAIL, identity.email());
            c.set(AuthContext.BEARER_IDENTITY, identity);
            c.next();
        };
    }

    /** {@code http.Error} with the challenge go-sdk adds to a 401 or 403. */
    static void reject(Ctx c, int code, String message, String error, String metadata, boolean write) {
        if (code == 401 || code == 403) {
            List<String> params = new ArrayList<>();
            if (!error.isEmpty()) {
                params.add("error=\"" + error + "\"");
            }
            params.add("resource_metadata=\"" + metadata + "\"");
            if (write) {
                params.add("scope=\"" + Scopes.WRITE + "\"");
            }
            c.responseHeaders().add("WWW-Authenticate", "Bearer " + String.join(", ", params));
        }
        c.responseHeaders().del("Content-Length");
        c.header("Content-Type", "text/plain; charset=utf-8");
        c.header("X-Content-Type-Options", "nosniff");
        c.string(code, message + "\n");
        c.abort();
    }
}
