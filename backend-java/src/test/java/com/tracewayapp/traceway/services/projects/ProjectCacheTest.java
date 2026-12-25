package com.tracewayapp.traceway.services.projects;

import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import com.tracewayapp.traceway.services.notifications.ClosesDatabases;
import com.tracewayapp.traceway.services.notifications.TestServer;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

@ExtendWith(ClosesDatabases.class)
class ProjectCacheTest {
    private TestServer server;
    private ProjectCache cache;
    private ProjectRepository projects;

    @BeforeEach
    void start(@TempDir Path directory) throws Exception {
        server = new TestServer(directory, Map.of());
        cache = server.parts.get(ProjectCache.class);
        projects = server.parts.get(ProjectRepository.class);
        cache.refresh();
    }

    private Project created() {
        return server.parts.get(ProjectCreation.class).create("Web", "react", server.organization, server.alice);
    }

    @Test
    void aNewProjectIsKnownByItsIdAndBothTokens() {
        Project project = created();
        assertEquals(project, cache.getById(project.id()));
        assertEquals(project, cache.getByToken(project.token()));
        assertEquals(project, cache.getBySourceMapToken(project.sourceMapToken()));
        assertEquals(2, cache.entries());
    }

    @Test
    void aReplacedUploadTokenStopsWorking() {
        Project project = created();
        String token = server.parts.get(ProjectService.class).renewSourceMapToken(project.id());
        assertNull(cache.getBySourceMapToken(project.sourceMapToken()));
        assertEquals(project.id(), cache.getBySourceMapToken(token).id());
        assertEquals(token, cache.getByToken(project.token()).sourceMapToken());
    }

    @Test
    void newSettingsKeepTheTokens() {
        Project project = created();
        cache.updateSourceMapToken(project.id(), "renewed meanwhile");
        cache.updateProject(new Project(project.id(), "Shop", "other", "svelte", null, project.createdAt(), null, false, null,
                List.of(), List.of(), List.of("de")));
        Project cached = cache.getByToken(project.token());
        assertEquals("Shop", cached.name());
        assertEquals("renewed meanwhile", cached.sourceMapToken());
        assertEquals(server.organization, cached.organizationId());
        assertNull(cache.getByToken("other"));
    }

    /** No language pack is a choice, null means the default one. */
    @Test
    void noLanguagePackStaysAChoice() {
        Project project = created();
        cache.updateProject(new Project(project.id(), "Web", "", "react", null, project.createdAt(), null, false, null,
                List.of(), List.of(), List.of()));
        assertEquals(List.of(), cache.getByToken(project.token()).aiFlaggedLanguages());
        assertEquals(List.of(), cache.getById(project.id()).aiFlaggedLanguages());
    }

    @Test
    void whatAnotherServerDidIsReadAgain() {
        Project project = created();
        projects.setSourceMapToken(project.id(), "from elsewhere");
        cache.reload(project.id());
        assertNull(cache.getBySourceMapToken(project.sourceMapToken()));
        assertEquals(project.id(), cache.getBySourceMapToken("from elsewhere").id());

        projects.delete(server.project);
        projects.delete(project.id());
        cache.reload(server.project);
        cache.refresh();
        assertEquals(0, cache.entries());
        assertNull(cache.getByToken(project.token()));
        assertNull(cache.getBySourceMapToken("from elsewhere"));
    }
}
