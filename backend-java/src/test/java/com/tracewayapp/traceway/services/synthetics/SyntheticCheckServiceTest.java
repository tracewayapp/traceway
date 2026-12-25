package com.tracewayapp.traceway.services.synthetics;

import com.tracewayapp.traceway.app.bindings.MonitorDatabase;
import com.tracewayapp.traceway.dto.synthetics.CheckRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.synthetics.CheckType;
import com.tracewayapp.traceway.models.synthetics.SyntheticCheck;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SyntheticCheckServiceTest {
    private static final String CONFIG = "{\"url\":\"https://example.com\"}";

    private MonitorDatabase db;
    private SyntheticCheckService service;

    @BeforeEach
    void open(@TempDir Path dir) {
        db = new MonitorDatabase(dir);
        service = db.parts.get(SyntheticCheckService.class);
    }

    @AfterEach
    void close() {
        db.close();
    }

    private static CheckRequest request(String name, String type, RawJson config, Boolean enabled) {
        return new CheckRequest(name, type, 60, 10, 2, config, enabled);
    }

    @Test
    void anEditKeepsTheTypeAndWhatItLeavesOut() {
        SyntheticCheck check = db.check(CheckType.HTTP, CONFIG, 60, 1, Instant.now());
        SyntheticCheck edited = service.update(db.project, check.id(), true, request(" Shop ", CheckType.TCP, null, null));
        assertEquals("Shop", edited.name());
        assertEquals(CheckType.HTTP, edited.checkType());
        assertEquals(new RawJson(CONFIG), edited.config());
        assertEquals(2, db.reload(check).failureThreshold());
    }

    @Test
    void pausingDropsQueuedRuns() {
        SyntheticCheck check = db.check(CheckType.HTTP, CONFIG, 60, 1, Instant.now());
        service.runNow(db.project, check.id());
        assertEquals(1, db.runs().size());
        assertEquals("A run for this check is already queued.",
                assertThrows(ApiException.class, () -> service.runNow(db.project, check.id())).getMessage());
        assertFalse(service.update(db.project, check.id(), false, request("Shop", "", null, false)).enabled());
        assertEquals(List.of(), db.runs());
    }

    @Test
    void anAgentMaySaveABrowserProbeButNotItsScript() {
        SyntheticCheck check = db.check(CheckType.BROWSER, "{\"script\":\"test\"}", 60, 1, Instant.now());
        assertEquals("Shop", service.update(db.project, check.id(), true, request("Shop", "", null, null)).name());
        CheckRequest script = request("Shop", CheckType.BROWSER, new RawJson("{\"script\":\"other\"}"), null);
        assertEquals(403, assertThrows(ApiException.class, () -> service.update(db.project, check.id(), true, script)).status());
        assertEquals(403, assertThrows(ApiException.class, () -> service.create(db.project, true, script)).status());
        assertEquals(script.config(), service.update(db.project, check.id(), false, script).config());
    }

    @Test
    void aCheckOfAnotherProjectDoesNotExist() {
        SyntheticCheck check = db.check(CheckType.HTTP, CONFIG, 60, 1, Instant.now());
        UUID other = UUID.randomUUID();
        CheckRequest invalid = request("", "", null, null);
        assertEquals(404, assertThrows(ApiException.class, () -> service.update(other, check.id(), false, invalid)).status());
        assertEquals(404, assertThrows(ApiException.class, () -> service.delete(other, check.id())).status());
        assertEquals(422, assertThrows(ApiException.class,
                () -> service.update(db.project, check.id(), false, invalid)).status());
    }
}
