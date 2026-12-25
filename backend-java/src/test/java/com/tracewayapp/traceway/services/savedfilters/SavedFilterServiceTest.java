package com.tracewayapp.traceway.services.savedfilters;

import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.controllers.TelemetryDatabase;
import com.tracewayapp.traceway.dto.savedfilters.SavedFilterCreateRequest;
import com.tracewayapp.traceway.dto.savedfilters.SavedFilterUpdateRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.metrics.SavedFilter;
import com.tracewayapp.traceway.models.metrics.SavedFilterWithCreator;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The scenarios of {@code saved_filter_sqlite_test.go} about who sees and changes a filter. */
class SavedFilterServiceTest {
    private static final int OWNER = 1;
    private static final int COLLEAGUE = 2;
    private static final int READER = 3;

    private final UUID project = UUID.randomUUID();
    private final UUID other = UUID.randomUUID();
    private TelemetryDatabase database;
    private SavedFilterService service;

    @BeforeEach
    void open(@TempDir Path dir) {
        database = new TelemetryDatabase(dir, Storage.SQLITE);
        service = database.parts.get(SavedFilterService.class);
        run("INSERT INTO organizations (id, name, timezone, created_at) VALUES (1, 'Acme', 'UTC', '2026-01-01T00:00:00Z')");
        for (int user : List.of(OWNER, COLLEAGUE, READER)) {
            run("INSERT INTO users (id, name, email, password, created_at) VALUES (?, ?, ?, 'x', '2026-01-01T00:00:00Z')", user,
                    "User " + user, user + "@example.test");
            run("INSERT INTO organization_users (organization_id, user_id, role, created_at) VALUES (1, ?, ?, '2026-01-01T00:00:00Z')",
                    user, user == READER ? "readonly" : "user");
        }
        for (UUID id : List.of(project, other)) {
            run("""
                    INSERT INTO projects (id, name, token, framework, organization_id, created_at)
                    VALUES (?, 'plant', ?, 'opentelemetry', 1, '2026-01-01T00:00:00Z')""", id.toString(), "token-" + id);
        }
    }

    @AfterEach
    void close() {
        database.close();
    }

    private void run(String sql, Object... values) {
        JdbcClient.create(database.db.main().dataSource()).sql(sql).params(values).update();
    }

    private SavedFilter save(int user, String visibility, String name) {
        return service.create(project, user, new SavedFilterCreateRequest(visibility, "logs", name, "minSeverity=17"));
    }

    private static SavedFilterUpdateRequest rename(String name) {
        return new SavedFilterUpdateRequest(null, name, null);
    }

    private static void refused(int status, String message, Executable action) {
        ApiException refusal = assertThrows(ApiException.class, action);
        assertEquals(status + " " + message, refusal.status() + " " + refusal.getMessage());
    }

    private List<Integer> listed(int user) {
        return service.list(project, user, "logs").stream().map(SavedFilterWithCreator::id).toList();
    }

    @Test
    void keepsPersonalFiltersToTheirOwner() {
        SavedFilter shared = save(OWNER, "", "Errors");
        SavedFilter own = save(OWNER, "personal", "Errors");
        assertEquals(null, shared.ownerId());
        assertEquals(OWNER, own.ownerId());
        refused(422, "A saved filter with this name already exists", () -> save(OWNER, "personal", "errors"));
        refused(422, "Visibility must be personal or shared", () -> save(OWNER, "public", "Other"));
        refused(422, "Save a new filter to change visibility",
                () -> service.update(project, OWNER, own.id(), new SavedFilterUpdateRequest("shared", null, null)));
        assertEquals(List.of(shared.id(), own.id()), listed(OWNER));
        for (int user : List.of(COLLEAGUE, READER)) {
            assertEquals(List.of(shared.id()), listed(user));
            refused(404, "Saved filter not found", () -> service.update(project, user, own.id(), rename("exposed")));
            refused(404, "Saved filter not found", () -> service.delete(project, user, own.id()));
            SavedFilter theirs = save(user, "personal", "Errors");
            assertEquals("My view", service.update(project, user, theirs.id(), rename(" My view ")).name());
            service.delete(project, user, theirs.id());
        }
        assertEquals(List.of(shared.id(), own.id()), listed(OWNER));
    }

    @Test
    void takesWriteAccessForSharedFilters() {
        SavedFilter shared = save(OWNER, "shared", "Errors");
        SavedFilter own = save(OWNER, "personal", "Mine");
        String refusal = "Project write access is required for shared filters";
        refused(403, refusal, () -> save(READER, "", "Errors"));
        refused(403, refusal, () -> service.update(project, READER, shared.id(), rename("changed")));
        refused(403, refusal, () -> service.delete(project, READER, shared.id()));
        refused(404, "Saved filter not found", () -> service.delete(other, OWNER, own.id()));
        assertEquals("Team", service.update(project, COLLEAGUE, shared.id(), rename("Team")).name());
        assertEquals("Team", service.update(project, OWNER, own.id(), rename("Team")).name());
        assertEquals(List.of("Team", "Team"), service.list(project, OWNER, "logs").stream().map(SavedFilterWithCreator::name).toList());
        service.delete(project, COLLEAGUE, shared.id());
        assertEquals(List.of(own.id()), listed(OWNER));
    }

    @Test
    void limitsEachGroupByItself() {
        for (int i = 0; i < 100; i++) {
            save(OWNER, "personal", "Filter " + i);
        }
        refused(422, "A page can have at most 100 filters in this group", () -> save(OWNER, "personal", "One more"));
        save(OWNER, "shared", "One more");
        save(COLLEAGUE, "personal", "One more");
        refused(422, "Unsupported saved filter page",
                () -> service.create(project, OWNER, new SavedFilterCreateRequest("", "not-a-page", "x", "preset=1h")));
        refused(400, "Unsupported saved filter page", () -> service.list(project, OWNER, "nope"));
    }
}
