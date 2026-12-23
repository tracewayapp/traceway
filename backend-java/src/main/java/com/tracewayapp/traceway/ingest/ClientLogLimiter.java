package com.tracewayapp.traceway.ingest;

import com.tracewayapp.traceway.http.IpAddresses;
import com.tracewayapp.traceway.telemetry.model.ExceptionStackTrace;
import com.tracewayapp.traceway.util.Uuids;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Bounds how many log records one address may store for a browser or mobile project per 30 seconds. Counts live in this
 * process, by server receipt time.
 */
public final class ClientLogLimiter {
    public static final Duration WINDOW = Duration.ofSeconds(30);
    public static final String REVIEW_MESSAGE = "Client log volume exceeded: review this device or shared network";

    static final int MAX_KEYS = 65536;
    private static final int DEFAULT_LIMIT = 1000;
    private static final List<String> REVIEW_ATTRIBUTES =
            List.of("device.id", "device.model.name", "service.instance.id", "user.id", "user_agent.original");

    /**
     * What one request may store.
     *
     * @param flagged   the first loss of its window, which files a review issue
     * @param saturated nothing was admitted because too many addresses are being tracked
     */
    public record Admission(int ordinary, int priority, boolean flagged, boolean saturated) {}

    private record Key(UUID projectId, String ip) {}

    private static final class Bucket {
        final Instant start;
        int ordinary;
        int priority;
        boolean flagged;

        Bucket(Instant start) {
            this.start = start;
        }

        boolean isOver(Instant now) {
            return Duration.between(start, now).compareTo(WINDOW) >= 0;
        }
    }

    private static final class Shared {
        static final ClientLogLimiter INSTANCE = new ClientLogLimiter(EnvNumber.positive("CLIENT_LOG_LIMIT_30S", DEFAULT_LIMIT));
    }

    private final int limit;
    private final Map<Key, Bucket> buckets = new HashMap<>();
    private Instant swept = Instant.MIN;

    public ClientLogLimiter(int limit) {
        this.limit = Math.max(1, limit);
    }

    /** The limiter of this process, sized by {@code CLIENT_LOG_LIMIT_30S}. */
    public static ClientLogLimiter shared() {
        return Shared.INSTANCE;
    }

    /**
     * Admits a request's ordinary records and its priority records (session lifecycle and exception events), each from an
     * allowance of the limit's size. They are counted apart because an SDK sends an exception and then the breadcrumbs
     * before it on the same transport: ordinary records that fill their window must not take the room of the next exception
     * or session end.
     */
    public synchronized Admission admit(UUID projectId, String ip, int ordinary, int priority, Instant now) {
        if (ordinary + priority == 0) {
            return new Admission(0, 0, false, false);
        }
        sweep(now);
        Key key = new Key(projectId, canonicalIp(ip));
        Bucket bucket = buckets.get(key);
        if (bucket == null && buckets.size() >= MAX_KEYS) {
            // An address still in its window is never evicted to make room for a new one.
            return new Admission(0, 0, false, true);
        }
        if (bucket == null || bucket.isOver(now)) {
            bucket = new Bucket(now);
            buckets.put(key, bucket);
        }
        int acceptedOrdinary = Math.min(ordinary, limit - bucket.ordinary);
        int acceptedPriority = Math.min(priority, limit - bucket.priority);
        bucket.ordinary += acceptedOrdinary;
        bucket.priority += acceptedPriority;
        boolean flagged = acceptedOrdinary + acceptedPriority < ordinary + priority && !bucket.flagged;
        bucket.flagged |= flagged;
        return new Admission(acceptedOrdinary, acceptedPriority, flagged, false);
    }

    private void sweep(Instant now) {
        if (swept.equals(Instant.MIN) || Duration.between(swept, now).compareTo(WINDOW) >= 0) {
            buckets.values().removeIf(bucket -> bucket.isOver(now));
            swept = now;
        }
    }

    /** The issue that asks a person to look at a client whose records were dropped. */
    public ExceptionStackTrace review(UUID projectId, String ip, int dropped, UUID sessionId, Map<String, String> attributes) {
        Map<String, String> shown = new HashMap<>();
        for (String key : REVIEW_ATTRIBUTES) {
            String value = attributes.getOrDefault(key, "");
            if (!value.isEmpty()) {
                shown.put(key, value);
            }
        }
        shown.put("client.ip", canonicalIp(ip));
        shown.put("traceway.review.reason", "client_log_rate_limit");
        shown.put("traceway.logs.dropped", Integer.toString(dropped));
        shown.put("traceway.logs.limit_30s", Integer.toString(limit));
        return new ExceptionStackTrace(Uuids.random(), projectId, "", "", "", reviewHash(), REVIEW_MESSAGE, Instant.now(), shown,
                "", "", true, sessionId);
    }

    private static String reviewHash() {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(REVIEW_MESSAGE.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** One spelling per address, so an IPv4-mapped or expanded IPv6 form shares the window of its canonical one. */
    private static String canonicalIp(String ip) {
        byte[] parsed = IpAddresses.parse(ip);
        return parsed == null ? "unknown" : IpAddresses.format(parsed);
    }
}
