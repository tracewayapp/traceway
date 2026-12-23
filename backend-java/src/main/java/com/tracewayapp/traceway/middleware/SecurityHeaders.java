package com.tracewayapp.traceway.middleware;

import com.tracewayapp.traceway.http.Handler;

/**
 * {@code middleware.SecurityHeaders}: no framing except for public status pages and the shared dashboard, which
 * must stay embeddable.
 */
public final class SecurityHeaders {
    private SecurityHeaders() {}

    public static final Handler SECURITY_HEADERS = c -> {
        String path = c.path();
        if (path.equals("/embed/dashboard") || path.startsWith("/status/") || path.startsWith("/api/status/")) {
            c.header("Content-Security-Policy", "base-uri 'self'; form-action 'self'");
        } else {
            c.header("X-Frame-Options", "DENY");
            c.header("Content-Security-Policy", "frame-ancestors 'none'; base-uri 'self'; form-action 'self'");
        }
        c.header("Referrer-Policy", "strict-origin-when-cross-origin");
        c.header("X-Content-Type-Options", "nosniff");
        c.next();
    };
}
