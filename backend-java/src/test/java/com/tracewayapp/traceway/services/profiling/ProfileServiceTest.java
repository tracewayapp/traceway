package com.tracewayapp.traceway.services.profiling;

import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.controllers.TelemetryDatabase;
import com.tracewayapp.traceway.dto.telemetry.Period;
import com.tracewayapp.traceway.dto.telemetry.ProfileStacksRequest;
import com.tracewayapp.traceway.dto.telemetry.ProfileTypesRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.models.telemetry.ProfileSample;
import com.tracewayapp.traceway.models.telemetry.ProfileType;
import com.tracewayapp.traceway.repositories.telemetry.ProfileRepository;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ProfileServiceTest {
    private static final UUID PROJECT = UUID.randomUUID();
    private static final String CPU = "\"serviceName\": \"api\", \"type\": \"cpu\"";

    private static void refused(int status, String message, Executable read) {
        ApiException refused = assertThrows(ApiException.class, read);
        assertEquals(status, refused.status());
        assertEquals(message, refused.getMessage());
    }

    @Test
    void checksASelection(@TempDir Path dir) {
        try (TelemetryDatabase database = new TelemetryDatabase(dir, Storage.SQLITE)) {
            ProfileService service = database.parts.get(ProfileService.class);
            refused(400, "serviceName is required",
                    () -> service.types(PROJECT, Json.decode("{}", ProfileTypesRequest.class)));
            refused(400, "serviceName and type are required",
                    () -> service.flameGraph(PROJECT, Json.decode("{\"type\": \"cpu\"}", ProfileStacksRequest.class)));
            refused(400, "label filter key is not in the project's profile label allowlist", () -> service.flameGraph(PROJECT,
                    Json.decode("{" + CPU + ", \"labels\": {\"user\": \"a\"}}", ProfileStacksRequest.class)));
            refused(400, "appVersion and serverName must be at most 200 characters", () -> service.flameGraph(PROJECT,
                    Json.decode("{" + CPU + ", \"serverName\": \"" + "a".repeat(201) + "\"}", ProfileStacksRequest.class)));
            refused(404, "no profile data for the selected range",
                    () -> service.pprof(PROJECT, Json.decode("{" + CPU + ", \"labels\": {\"endpoint\": \"GET /\"}}",
                            ProfileStacksRequest.class)));
        }
    }

    @Test
    void looksForTypesThirtyDaysBack(@TempDir Path dir) {
        try (TelemetryDatabase database = new TelemetryDatabase(dir, Storage.SQLITE)) {
            Instant end = Instant.parse("2026-02-10T00:00:00Z");
            database.parts.get(ProfileRepository.class).insertSamples(List.of(sample("cpu", end.minus(Duration.ofDays(20))),
                    sample("wall", end.minus(Duration.ofDays(40)))));
            ProfileService service = database.parts.get(ProfileService.class);
            Period lastHour = new Period(end.minusSeconds(3600), end);
            assertEquals(List.of(new ProfileType("cpu", "ns", false)),
                    service.types(PROJECT, new ProfileTypesRequest(lastHour, "api")));
            assertEquals(List.of(), service.types(PROJECT, new ProfileTypesRequest(new Period(null, null), "api")));
        }
    }

    private static ProfileSample sample(String type, Instant at) {
        return new ProfileSample(PROJECT, UUID.randomUUID(), "api", type, "ns", false, at, at, 1, 1, Map.of(), "", "");
    }
}
