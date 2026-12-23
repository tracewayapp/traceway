package com.tracewayapp.traceway.middleware;

import com.fasterxml.jackson.databind.JsonNode;
import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.GoUrl;
import com.tracewayapp.traceway.http.Handler;
import com.tracewayapp.traceway.json.GoJson;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** {@code rate_limit.middleware.go}: fixed-window in-memory limits. */
public final class RateLimit {
    private RateLimit() {}

    /** {@code FixedWindowLimiter}: stale buckets are swept on every call. */
    public static final class FixedWindowLimiter {
        private final int max;
        private final long windowNanos;
        private final Map<String, long[]> buckets = new HashMap<>();

        public FixedWindowLimiter(int max, Duration window) {
            this.max = max;
            this.windowNanos = window.toNanos();
        }

        /** Consumes a slot; returns 0 when allowed, else the nanoseconds until the window resets. */
        public synchronized long take(String key) {
            long now = System.nanoTime();
            for (Iterator<long[]> it = buckets.values().iterator(); it.hasNext(); ) {
                if (now - it.next()[0] > windowNanos) {
                    it.remove();
                }
            }
            long[] b = buckets.computeIfAbsent(key, k -> new long[] {now, 0});
            b[1]++;
            if (b[1] <= max) {
                return 0;
            }
            return Math.max(1, b[0] + windowNanos - now);
        }

        public boolean allow(String key) {
            return take(key) == 0;
        }
    }

    static void reject(Ctx c, long retryAfterNanos) {
        long seconds = Math.max(1, (long) Math.ceil(retryAfterNanos / 1e9));
        c.header("Retry-After", Long.toString(seconds));
        c.abortWithStatusJson(429, GoJson.error("Too many requests, try again in " + seconds + "s"));
    }

    static Handler withKey(int max, Duration window, Function<Ctx, String> key) {
        FixedWindowLimiter limiter = new FixedWindowLimiter(max, window);
        return c -> {
            long wait = limiter.take(key.apply(c));
            if (wait != 0) {
                reject(c, wait);
                return;
            }
            c.next();
        };
    }

    /** {@code RateLimitPerIP}. Each call makes a new limiter (a route's own budget). */
    public static Handler perIp(int max, Duration window) {
        return withKey(max, window, Ctx::clientIP);
    }

    /** {@code RateLimitPerUser}: keyed by the authenticated user, else the client IP. */
    public static Handler perUser(int max, Duration window) {
        return withKey(max, window, c -> {
            int userId = AuthContext.userId(c);
            return userId != 0 ? "u:" + userId : "ip:" + c.clientIP();
        });
    }

    /**
     * {@code RateLimitOAuthTokenPerIP}: a device-code grant over the limit is told {@code slow_down} (400), any other
     * grant gets the 429. One instance is shared by both token routes.
     */
    public static Handler oauthTokenPerIp(int max, Duration window) {
        FixedWindowLimiter limiter = new FixedWindowLimiter(max, window);
        return c -> {
            long wait = limiter.take(c.clientIP());
            if (wait == 0) {
                c.next();
                return;
            }
            String grant = grantType(c);
            if (grant == null) {
                return;
            }
            if (grant.equals("device_code") || grant.equals("urn:ietf:params:oauth:grant-type:device_code")) {
                c.abortWithStatusJson(400, GoJson.error("slow_down"));
                return;
            }
            reject(c, wait);
        };
    }

    private static String grantType(Ctx c) {
        if (!Bodies.bufferRequestBody(c, Bodies.MAX_AUTH_BODY_BYTES)) {
            return null;
        }
        if (c.bodyEmpty()) {
            return "";
        }
        byte[] data;
        try {
            data = c.body();
        } catch (IOException e) {
            return "";
        }
        if (c.contentType().startsWith("application/json")) {
            try {
                JsonNode n = GoJson.MAPPER.readTree(data);
                JsonNode g = n == null ? null : n.get("grant_type");
                return g != null && g.isTextual() ? g.asText() : "";
            } catch (IOException e) {
                return "";
            }
        }
        List<String> v = GoUrl.parseQuery(new String(data, StandardCharsets.UTF_8)).get("grant_type");
        return v == null || v.isEmpty() ? "" : v.getFirst();
    }
}
