package com.tracewayapp.traceway.middleware;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.http.Handler;
import com.tracewayapp.traceway.http.IpAddresses;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * {@code warnOnUntrustedForwardedFor}: logs once when a forwarding header arrives from a peer outside
 * TRUSTED_PROXIES (the header is then ignored for the client IP).
 */
public final class ForwardedForWarning {
    private ForwardedForWarning() {}

    public static Handler handler(List<IpAddresses.Net> trusted) {
        AtomicBoolean warned = new AtomicBoolean();
        return c -> {
            if (!warned.get() && (!c.header("X-Forwarded-For").isEmpty() || !c.header("X-Real-IP").isEmpty())) {
                String peer = c.remoteIP();
                byte[] ip = IpAddresses.parse(peer);
                if (ip != null && !IpAddresses.containsAny(trusted, ip) && warned.compareAndSet(false, true)) {
                    Log.logf("X-Forwarded-For or X-Real-IP received from %s, which is not in TRUSTED_PROXIES. The header is ignored, so per-IP rate limits and session client IPs see that address instead of the real client. If %s is your proxy or CDN, add its range to TRUSTED_PROXIES.", peer, peer);
                }
            }
            c.next();
        };
    }
}
