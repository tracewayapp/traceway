package com.tracewayapp.traceway.services.ingest;

import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.models.telemetry.Endpoint;
import com.tracewayapp.traceway.models.telemetry.ExceptionStackTrace;
import com.tracewayapp.traceway.repositories.telemetry.SpanWrite;
import com.tracewayapp.traceway.util.Strings;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Leaves the healthy healthcheck requests of a project that asked for it out of an upload. */
public final class Healthchecks {
    private static final Set<String> PATHS = Set.of("/health", "/healthz", "/healthcheck", "/health-check", "/health_check",
            "/ping", "/livez", "/readyz", "/live", "/ready", "/alive", "/up", "/heartbeat", "/status", "/ht",
            "/actuator/health");

    /** Names one span of one trace inside an upload. */
    public record SpanKey(String traceId, String spanId) {}

    public record Filtered(List<Endpoint> endpoints, Set<SpanKey> dropped) {}

    private Healthchecks() {}

    /** A healthcheck whose trace carries an exception in the same upload is kept. */
    public static Filtered filter(Project project, List<Endpoint> endpoints, List<ExceptionStackTrace> exceptions) {
        if (!project.dropHealthyHealthchecks() || endpoints.isEmpty()) {
            return new Filtered(endpoints, Set.of());
        }
        Set<String> failing = new HashSet<>();
        exceptions.forEach(exception -> failing.add(exception.traceId()));
        failing.remove("");
        Set<SpanKey> dropped = new HashSet<>();
        List<Endpoint> kept = new ArrayList<>(endpoints.size());
        for (Endpoint endpoint : endpoints) {
            if (isHealthy(project, endpoint.endpoint(), endpoint.statusCode()) && !failing.contains(endpoint.traceId())) {
                dropped.add(new SpanKey(endpoint.traceId(), endpoint.spanId()));
            } else {
                kept.add(endpoint);
            }
        }
        return new Filtered(kept, dropped);
    }

    public static boolean isHealthy(Project project, String endpoint, int statusCode) {
        int space = endpoint.indexOf(' ');
        if (statusCode >= 400 || space < 0) {
            return false;
        }
        String method = endpoint.substring(0, space);
        return (method.equals("GET") || method.equals("HEAD"))
                && isHealthcheckPath(endpoint.substring(space + 1), project.healthcheckPaths());
    }

    static boolean isHealthcheckPath(String sent, List<String> patterns) {
        String path = Strings.trimSpace(sent).toLowerCase(Locale.ROOT);
        if (path.length() > 1) {
            path = Strings.trimRight(path, '/');
        }
        if (PATHS.contains(path) || path.startsWith("/actuator/health/") || path.endsWith("/health")) {
            return true;
        }
        for (String pattern : patterns == null ? List.<String>of() : patterns) {
            if (matches(path, Strings.trimSpace(pattern).toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    /** A leading or trailing star matches anything there; a lone star is no pattern. */
    private static boolean matches(String path, String pattern) {
        if (pattern.isEmpty() || pattern.equals("*")) {
            return false;
        }
        boolean anyStart = pattern.startsWith("*");
        boolean anyEnd = pattern.endsWith("*");
        if (anyStart && anyEnd) {
            return path.contains(pattern.substring(1, pattern.length() - 1));
        }
        if (anyStart) {
            return path.endsWith(pattern.substring(1));
        }
        if (anyEnd) {
            return path.startsWith(pattern.substring(0, pattern.length() - 1));
        }
        return path.equals(pattern.length() > 1 ? Strings.trimRight(pattern, '/') : pattern);
    }

    /**
     * Removes the dropped spans and everything under them, stopping at a retained span: a task or an AI call started by a
     * healthcheck keeps its own spans.
     */
    public static List<SpanWrite> dropSubtrees(List<SpanWrite> spans, Set<SpanKey> dropped, Set<SpanKey> retained) {
        if (dropped.isEmpty()) {
            return spans;
        }
        Map<SpanKey, List<Integer>> children = new HashMap<>();
        Deque<Integer> pending = new ArrayDeque<>();
        for (int i = 0; i < spans.size(); i++) {
            SpanWrite span = spans.get(i);
            if (dropped.contains(key(span))) {
                pending.push(i);
            }
            if (!span.parentSpanId().isEmpty()) {
                children.computeIfAbsent(new SpanKey(span.traceId(), span.parentSpanId()), parent -> new ArrayList<>()).add(i);
            }
        }
        Set<Integer> removed = new HashSet<>();
        while (!pending.isEmpty()) {
            int index = pending.pop();
            SpanKey key = key(spans.get(index));
            if (!retained.contains(key) && removed.add(index)) {
                children.getOrDefault(key, List.of()).forEach(pending::push);
            }
        }
        List<SpanWrite> kept = new ArrayList<>(spans.size() - removed.size());
        for (int i = 0; i < spans.size(); i++) {
            if (!removed.contains(i)) {
                kept.add(spans.get(i));
            }
        }
        return kept;
    }

    private static SpanKey key(SpanWrite span) {
        return new SpanKey(span.traceId(), span.spanId());
    }
}
