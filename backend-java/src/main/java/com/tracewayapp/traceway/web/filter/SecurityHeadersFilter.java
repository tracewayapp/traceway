package com.tracewayapp.traceway.web.filter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Nothing may be shown in a frame but public status pages and shared dashboards, which are made to be embedded. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class SecurityHeadersFilter extends OncePerRequestFilter {
    private static final String FRAME_OPTIONS = "X-Frame-Options";
    private static final String CONTENT_SECURITY_POLICY = "Content-Security-Policy";
    private static final String BASE_POLICY = "base-uri 'self'; form-action 'self'";

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        response.setHeader(FRAME_OPTIONS, "DENY");
        response.setHeader(CONTENT_SECURITY_POLICY, "frame-ancestors 'none'; " + BASE_POLICY);
        response.setHeader("Referrer-Policy", "strict-origin-when-cross-origin");
        response.setHeader("X-Content-Type-Options", "nosniff");
        String path = request.getServletPath();
        if (path.equals("/embed/dashboard") || path.startsWith("/status/") || path.startsWith("/api/status/")) {
            allowFraming(response);
        }
        chain.doFilter(request, response);
    }

    public static void allowFraming(HttpServletResponse response) {
        response.setHeader(FRAME_OPTIONS, null);
        response.setHeader(CONTENT_SECURITY_POLICY, BASE_POLICY);
    }
}
