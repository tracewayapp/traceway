package com.tracewayapp.traceway.services.synthetics;

import com.tracewayapp.traceway.app.bindings.MonitorDatabase;
import com.tracewayapp.traceway.dto.synthetics.IncidentCreateRequest;
import com.tracewayapp.traceway.dto.synthetics.IncidentEditRequest;
import com.tracewayapp.traceway.dto.synthetics.IncidentUpdateRequest;
import com.tracewayapp.traceway.dto.synthetics.StatusPageRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.synthetics.CheckIncident;
import com.tracewayapp.traceway.models.synthetics.CheckType;
import com.tracewayapp.traceway.models.synthetics.IncidentUpdate;
import com.tracewayapp.traceway.models.synthetics.SyntheticCheck;
import com.tracewayapp.traceway.repositories.transactional.CheckIncidentRepository;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class IncidentServiceTest {
    private static final String START = "2026-12-01T10:00:00Z";
    private static final String END = "2026-12-01T11:00:00Z";

    private MonitorDatabase db;
    private IncidentService service;
    private int organization;
    private int user;
    private SyntheticCheck check;
    private int statusPage;

    @BeforeEach
    void open(@TempDir Path dir) {
        db = new MonitorDatabase(dir);
        service = db.parts.get(IncidentService.class);
        organization = db.organization();
        user = db.user();
        check = db.check(CheckType.HTTP, "{}", 60, 1, Instant.now());
        statusPage = db.parts.get(StatusPageService.class).create(organization, "",
                new StatusPageRequest("Shop", "shop", true, List.of(check.id()), "", "", "")).id();
    }

    @AfterEach
    void close() {
        db.close();
    }

    private List<String> timeline(CheckIncident incident) {
        return service.timeline(incident.id()).stream().map(IncidentUpdate::status).toList();
    }

    @Test
    void anUpdateResolvesARecordedIncidentAndAnEditReopensIt() {
        CheckIncident incident = service.create(organization, statusPage, user, new IncidentCreateRequest(" Slow ", START, "", ""));
        assertEquals("Slow", incident.title());
        service.addUpdate(organization, incident.id(), user, new IncidentUpdateRequest(IncidentUpdate.RESOLVED, "Fixed"));
        assertNotNull(service.get(organization, incident.id()).resolvedAt());
        CheckIncident renamed = service.update(organization, incident.id(), user, new IncidentEditRequest("Slower", null, null));
        assertNotNull(renamed.resolvedAt());
        assertNull(service.update(organization, incident.id(), user, new IncidentEditRequest("Slower", null, "")).resolvedAt());
        assertNull(service.get(organization, incident.id()).resolvedAt());
        assertEquals(List.of("investigating", "resolved", "investigating"), timeline(incident).reversed());
    }

    @Test
    void theTimesOfAMonitorsIncidentAreItsOwn() {
        CheckIncidentRepository incidents = db.parts.get(CheckIncidentRepository.class);
        int id = db.db.transaction(() -> incidents.open(
                new CheckIncident(0, check.id(), db.project, null, "", Instant.now(), null, "timeout")));
        assertEquals("Payments", service.update(organization, id, user, new IncidentEditRequest("Payments", null, null)).title());
        assertEquals(422, assertThrows(ApiException.class,
                () -> service.update(organization, id, user, new IncidentEditRequest("Other", "", null))).status());
        assertEquals(422, assertThrows(ApiException.class, () -> service.addUpdate(organization, id, user,
                new IncidentUpdateRequest(IncidentUpdate.RESOLVED, ""))).status());
        assertEquals(422, assertThrows(ApiException.class, () -> service.delete(organization, id)).status());
        assertEquals("Payments", service.get(organization, id).title());
    }

    @Test
    void refusesAnEndBeforeTheStart() {
        assertEquals("Resolved at must not be before started at.", assertThrows(ApiException.class, () -> service
                .create(organization, statusPage, user, new IncidentCreateRequest("Slow", END, START, ""))).getMessage());
        assertEquals(List.of(), service.recent(organization));
    }

    @Test
    void anotherOrganizationSeesNothing() {
        CheckIncident incident = service.create(organization, statusPage, user, new IncidentCreateRequest("Slow", START, END, ""));
        assertEquals(List.of("resolved"), timeline(incident));
        assertEquals(404, assertThrows(ApiException.class, () -> service.get(organization + 1, incident.id())).status());
        assertEquals(404, assertThrows(ApiException.class, () -> service.create(organization + 1, statusPage, user,
                new IncidentCreateRequest("", "", "", ""))).status());
    }
}
