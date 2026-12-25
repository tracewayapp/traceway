package com.tracewayapp.traceway.services.ingest;

import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.models.telemetry.Endpoint;
import com.tracewayapp.traceway.models.telemetry.ExceptionStackTrace;
import com.tracewayapp.traceway.services.ingest.Healthchecks.SpanKey;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The tables of Go's healthcheck.service_test.go. */
class HealthchecksTest {
    private static Project project(boolean drops, String... paths) {
        return new Project(UUID.randomUUID(), "Shop", "token", "opentelemetry", 1, Instant.EPOCH, null, drops,
                List.of(paths), List.of(), List.of(), List.of());
    }

    private static Endpoint endpoint(String name, int status, String traceId, String spanId) {
        return new Endpoint(UUID.randomUUID(), UUID.randomUUID(), name, 1, Instant.EPOCH, status, 0, "", Map.of(), "", "",
                traceId, spanId, "", false, true);
    }

    @ParameterizedTest
    @CsvSource({
        "GET /health, 200, true", "GET /healthz, 200, true", "GET /healthcheck, 204, true", "GET /health-check, 200, true",
        "GET /health_check, 200, true", "GET /ping, 200, true", "GET /livez, 200, true", "GET /readyz, 200, true",
        "GET /live, 200, true", "GET /ready, 200, true", "GET /alive, 200, true", "GET /up, 200, true",
        "GET /heartbeat, 200, true", "GET /status, 200, true", "GET /ht, 200, true", "GET /ht/, 200, true",
        "GET /actuator/health, 200, true", "GET /actuator/health/liveness, 200, true", "GET /api/v1/health, 200, true",
        "HEAD /health, 200, true", "GET /HEALTH, 200, true", "GET /health, 301, true",
        "GET /health, 503, false", "GET /health, 404, false", "POST /health, 200, false", "/health, 200, false",
        "UNMATCHED, 200, false", "GET /api/users, 200, false", "GET /healthyrecipes, 200, false", "GET /api/shipping, 200, false",
        "GET /internal/probe, 200, true", "GET /checks/db, 200, true", "GET /svc/liveness, 200, true",
        "GET /internal/other, 200, false", "GET /internal/probe, 500, false"})
    void knowsAHealthyCheck(String name, int status, boolean healthy) {
        Project project = project(true, "/internal/probe", "/checks/*", "*/liveness");
        assertEquals(healthy, Healthchecks.isHealthy(project, name, status));
    }

    @Test
    void keepsAFailingCheckAndOneWithAnException() {
        Endpoint healthy = endpoint("GET /health", 200, "t-healthy", "e1");
        Endpoint failing = endpoint("GET /health", 503, "t-failing", "e2");
        Endpoint regular = endpoint("GET /api/users", 200, "t-regular", "e3");
        Endpoint broken = endpoint("GET /healthz", 200, "t-exception", "e4");
        ExceptionStackTrace exception = new ExceptionStackTrace(UUID.randomUUID(), UUID.randomUUID(), "t-exception", "e4-child",
                "", "", "", Instant.EPOCH, Map.of(), "", "", false, null);
        List<Endpoint> all = List.of(healthy, failing, regular, broken);

        Healthchecks.Filtered filtered = Healthchecks.filter(project(true), all, List.of(exception));
        assertEquals(List.of(failing, regular, broken), filtered.endpoints());
        assertEquals(Set.of(new SpanKey("t-healthy", "e1")), filtered.dropped());
        assertEquals(new Healthchecks.Filtered(all, Set.of()), Healthchecks.filter(project(false), all, List.of(exception)));
    }
}
