package com.tracewayapp.traceway.web.filter;

import com.tracewayapp.traceway.web.ApiRequest;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Puts the guarded {@link ApiRequest} in place of the container's request. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class ApiRequestFilter extends OncePerRequestFilter {
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        ApiRequest api = new ApiRequest(request);
        try {
            chain.doFilter(api, response);
        } finally {
            api.close();
        }
    }
}
