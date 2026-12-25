package com.tracewayapp.traceway.web.filter;

import com.tracewayapp.traceway.app.ServerOptions;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.util.IpAddresses;
import com.tracewayapp.traceway.web.ApiRequest;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Says once in the log that a proxy forwards the address of its clients without being trusted to. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 3)
class ForwardedForFilter extends OncePerRequestFilter {
    private final List<IpAddresses.Net> trusted;
    private final AtomicBoolean silent;

    ForwardedForFilter(ServerOptions options) {
        this.trusted = options.trustedProxies();
        this.silent = new AtomicBoolean(!options.config().server().trustedProxyHeader().isEmpty());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!silent.get() && (request.getHeader("X-Forwarded-For") != null || request.getHeader("X-Real-IP") != null)) {
            String peer = ApiRequest.of(request).remoteAddress();
            byte[] address = IpAddresses.parse(peer);
            if (address != null && !IpAddresses.containsAny(trusted, address) && silent.compareAndSet(false, true)) {
                Log.info("X-Forwarded-For or X-Real-IP received from %s, which is not in TRUSTED_PROXIES. The header is ignored,"
                        + " so per-IP rate limits and session client IPs see that address instead of the real client. If %s is"
                        + " your proxy or CDN, add its range to TRUSTED_PROXIES.", peer, peer);
            }
        }
        chain.doFilter(request, response);
    }
}
