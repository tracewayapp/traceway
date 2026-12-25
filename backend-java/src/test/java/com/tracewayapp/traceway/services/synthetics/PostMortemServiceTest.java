package com.tracewayapp.traceway.services.synthetics;

import com.tracewayapp.traceway.app.bindings.MonitorDatabase;
import com.tracewayapp.traceway.dto.PageRequest;
import com.tracewayapp.traceway.dto.synthetics.PostMortemRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.synthetics.CheckIncident;
import com.tracewayapp.traceway.models.synthetics.CheckType;
import com.tracewayapp.traceway.models.synthetics.PostMortem;
import com.tracewayapp.traceway.repositories.transactional.CheckIncidentRepository;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PostMortemServiceTest {
    private MonitorDatabase db;
    private PostMortemService service;
    private int user;

    @BeforeEach
    void open(@TempDir Path dir) {
        db = new MonitorDatabase(dir);
        db.organization();
        user = db.user();
        service = db.parts.get(PostMortemService.class);
    }

    @AfterEach
    void close() {
        db.close();
    }

    private static PostMortemRequest request(String title, String content, Integer incident, Instant expected) {
        return new PostMortemRequest(title, content, List.of("Redis"), incident, expected);
    }

    private List<List<String>> changes(int id) {
        return service.activity(db.project, id).stream().map(PostMortem.EventItem::changes).toList();
    }

    @Test
    void refusesAnEditOfWhatHasChangedSince() {
        PostMortem document = service.create(db.project, user, request("Outage", "a", null, null));
        PostMortem.Detail edited = service.update(db.project, document.id(), user,
                request("Outage", "b", null, document.updatedAt()));
        assertEquals("Ada", edited.updatedByName());
        assertEquals(409, assertThrows(ApiException.class, () -> service.update(db.project, document.id(), user,
                request("", "c", null, document.updatedAt()))).status());
        assertEquals("b", service.get(db.project, document.id()).contentMd());
    }

    @Test
    void savingWithoutAChangeIsNotAnEdit() {
        PostMortem document = service.create(db.project, user, request("Outage", "a", null, null));
        assertEquals(document.updatedAt(),
                service.update(db.project, document.id(), user, request(" Outage ", "a", null, null)).updatedAt());
        assertEquals(List.of(List.of()), changes(document.id()));
        service.update(db.project, document.id(), user, request("Outage 2", "b", null, null));
        assertEquals(List.of("title", "content"), changes(document.id()).getFirst());
    }

    @Test
    void anIncidentHasOnePostMortem() {
        int check = db.check(CheckType.HTTP, "{}", 60, 1, Instant.now()).id();
        int incident = db.db.transaction(() -> db.parts.get(CheckIncidentRepository.class)
                .open(new CheckIncident(0, check, db.project, null, "", Instant.now(), null, "")));
        service.create(db.project, user, request("Outage", "a", incident, null));
        assertEquals("This incident already has a post-mortem.", assertThrows(ApiException.class,
                () -> service.create(db.project, user, request("Outage 2", "a", incident, null))).getMessage());
        assertEquals(1, service.list(db.project, "", List.of(" REDIS ", ""), new PageRequest(1, 10)).pagination().total());
        assertEquals("The linked incident does not belong to this organization.", assertThrows(ApiException.class,
                () -> service.create(db.project, user, request("Outage 2", "a", incident + 1, null))).getMessage());
    }
}
