package com.tracewayapp.traceway.agentauth;

import com.tracewayapp.traceway.auth.Scopes;
import com.tracewayapp.traceway.http.Handler;
import com.tracewayapp.traceway.json.GoJson;

import java.util.List;

/** {@code WellKnownController}: RFC 8414 and RFC 9728 metadata at the origin root. */
public final class WellKnown {
    private WellKnown() {}

    public static final Handler AUTHORIZATION_SERVER = c -> {
        String issuer = Issuer.baseUrl(c);
        c.json(200, GoJson.h(
                "issuer", issuer,
                "authorization_endpoint", issuer + "/oauth/authorize",
                "token_endpoint", issuer + "/api/auth/token",
                "device_authorization_endpoint", issuer + "/api/auth/device/authorize",
                "registration_endpoint", issuer + "/api/oauth/register",
                "grant_types_supported", List.of("authorization_code", "urn:ietf:params:oauth:grant-type:device_code", "refresh_token"),
                "response_types_supported", List.of("code"),
                "code_challenge_methods_supported", List.of("S256"),
                "token_endpoint_auth_methods_supported", List.of("none"),
                "scopes_supported", List.of(Scopes.READ, Scopes.WRITE)));
    };

    public static final Handler PROTECTED_RESOURCE = resource("", List.of(Scopes.READ, Scopes.WRITE));
    public static final Handler PROTECTED_RESOURCE_MCP = resource("/mcp", List.of(Scopes.READ));
    public static final Handler PROTECTED_RESOURCE_MCP_WRITE = resource("/mcp/write", List.of(Scopes.WRITE));

    private static Handler resource(String suffix, List<String> scopes) {
        return c -> {
            String issuer = Issuer.baseUrl(c);
            c.json(200, GoJson.h("resource", issuer + suffix, "authorization_servers", List.of(issuer), "scopes_supported", scopes));
        };
    }
}
