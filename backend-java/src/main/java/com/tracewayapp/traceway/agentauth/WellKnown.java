package com.tracewayapp.traceway.agentauth;

import com.tracewayapp.traceway.auth.Scopes;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.json.GoJson;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.util.List;

/** {@code WellKnownController}: RFC 8414 and RFC 9728 metadata at the origin root. */
@Singleton
public final class WellKnown {
    private final Issuer issuer;

    @Inject
    WellKnown(Issuer issuer) {
        this.issuer = issuer;
    }

    public void authorizationServer(Ctx c) throws Exception {
        String issuer = this.issuer.baseUrl(c);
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
    }

    public void protectedResource(Ctx c) {
        resource(c, "", List.of(Scopes.READ, Scopes.WRITE));
    }

    public void protectedMcp(Ctx c) {
        resource(c, "/mcp", List.of(Scopes.READ));
    }

    public void protectedMcpWrite(Ctx c) {
        resource(c, "/mcp/write", List.of(Scopes.WRITE));
    }

    private void resource(Ctx c, String suffix, List<String> scopes) {
        String issuer = this.issuer.baseUrl(c);
        c.json(200, GoJson.h("resource", issuer + suffix, "authorization_servers", List.of(issuer), "scopes_supported", scopes));
    }
}
