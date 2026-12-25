package com.tracewayapp.traceway.web.filter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.Set;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Lets pages of other origins send telemetry and lets MCP clients in a browser sign in. These endpoints read no cookie, so
 * every origin is welcome. The dashboard's API is for its own origin only.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 2)
class CrossOriginFilter extends OncePerRequestFilter {
    private static final String TELEMETRY_HEADERS = "Content-Type, Content-Encoding, Authorization";
    private static final String CLIENT_HEADERS =
            "Authorization, Content-Type, Accept, Mcp-Session-Id, Mcp-Protocol-Version, Last-Event-ID";

    private record Policy(Set<String> paths, List<String> methods, String headers, String exposed, int maxAgeSeconds) {}

    private static final List<Policy> POLICIES = List.of(
            new Policy(Set.of("/api/report", "/api/recordings", "/api/profiles/ingest", "/api/otel/v1/traces",
                    "/api/otel/v1/metrics", "/api/otel/v1/logs", "/api/otel/v1development/profiles"),
                    List.of("POST", "OPTIONS"), TELEMETRY_HEADERS, "Retry-After", 7200),
            new Policy(Set.of("/api/otel/v1/opamp"), List.of("POST", "OPTIONS"), TELEMETRY_HEADERS + ", OpAMP-Instance-UID",
                    "Retry-After", 7200),
            new Policy(Set.of("/mcp", "/mcp/", "/mcp/write", "/mcp/write/"), List.of("GET", "POST", "DELETE", "OPTIONS"),
                    CLIENT_HEADERS, "Mcp-Session-Id, WWW-Authenticate", 600),
            new Policy(Set.of("/.well-known/oauth-authorization-server", "/.well-known/oauth-protected-resource",
                    "/.well-known/oauth-protected-resource/mcp", "/.well-known/oauth-protected-resource/mcp/write"),
                    List.of("GET", "OPTIONS"), CLIENT_HEADERS, "", 600),
            new Policy(Set.of("/api/auth/device/authorize", "/api/auth/device/token", "/api/auth/token", "/api/auth/logout",
                    "/api/oauth/register"), List.of("POST", "OPTIONS"), CLIENT_HEADERS, "", 600));

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getServletPath();
        for (Policy policy : POLICIES) {
            if (policy.paths().contains(path) && policy.methods().contains(request.getMethod())) {
                allow(policy, response);
                if (HttpMethod.OPTIONS.matches(request.getMethod())) {
                    response.setStatus(HttpServletResponse.SC_NO_CONTENT);
                    return;
                }
                break;
            }
        }
        chain.doFilter(request, response);
    }

    private static void allow(Policy policy, HttpServletResponse response) {
        response.setHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, "*");
        response.setHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_METHODS, String.join(", ", policy.methods()));
        response.setHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_HEADERS, policy.headers());
        if (!policy.exposed().isEmpty()) {
            response.setHeader(HttpHeaders.ACCESS_CONTROL_EXPOSE_HEADERS, policy.exposed());
        }
        response.setIntHeader(HttpHeaders.ACCESS_CONTROL_MAX_AGE, policy.maxAgeSeconds());
    }
}
