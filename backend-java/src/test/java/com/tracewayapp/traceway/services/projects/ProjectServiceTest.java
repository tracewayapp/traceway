package com.tracewayapp.traceway.services.projects;

import com.tracewayapp.traceway.dto.projects.CreateProjectRequest;
import com.tracewayapp.traceway.dto.projects.NewProject;
import com.tracewayapp.traceway.dto.projects.UpdateProjectRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.models.projects.UserProject;
import com.tracewayapp.traceway.monitoring.Recorder;
import com.tracewayapp.traceway.repositories.transactional.OrganizationRepository;
import com.tracewayapp.traceway.repositories.transactional.ProjectUserRoleRepository;
import com.tracewayapp.traceway.services.notifications.ClosesDatabases;
import com.tracewayapp.traceway.services.notifications.TestServer;
import io.opentelemetry.api.common.AttributeKey;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ExtendWith(ClosesDatabases.class)
class ProjectServiceTest {
    private TestServer server;
    private ProjectService projects;

    @BeforeEach
    void start(@TempDir Path directory) throws Exception {
        server = new TestServer(directory, Map.of());
        projects = server.parts.get(ProjectService.class);
    }

    private List<String> rolesOf(int userId) {
        return projects.list(userId).stream().map(UserProject::role).toList();
    }

    @Test
    void whoIsNoOwnerCanHaveARoleOfTheirOwnInAProject() {
        assertEquals(List.of("user"), rolesOf(server.bob));
        server.parts.get(ProjectUserRoleRepository.class).upsert(server.project, server.bob, "readonly");
        assertEquals(List.of("readonly"), rolesOf(server.bob));
        server.parts.get(OrganizationRepository.class).updateUserRole(server.organization, server.bob, "admin");
        assertEquals(List.of("admin"), rolesOf(server.bob));
        assertTrue(rolesOf(0).isEmpty());
    }

    @Test
    void onlyMembersWhoMayWriteCreateProjects() {
        CreateProjectRequest request = new CreateProjectRequest("Shop", "react", null);
        UserProject created = projects.create(server.project, server.alice, request);
        assertEquals(server.organization, created.project().organizationId());
        assertEquals("user", created.role());
        assertEquals(403, assertThrows(ApiException.class, () -> projects.create(server.project, 0, request)).status());
    }

    /** A client that offers a framework the server does not know is out of step with it. */
    @Test
    void anUnknownFrameworkOfANewProjectIsReported() throws Exception {
        try (Recorder recorder = new Recorder()) {
            assertEquals(422, assertThrows(ApiException.class, () -> projects.create(server.project, server.alice,
                    new CreateProjectRequest("Shop", "cobol", null))).status());
            assertThrows(ApiException.class, () -> projects.createAll(server.organization, server.alice,
                    List.of(new NewProject("Shop", "cobol"))));
            assertThrows(ApiException.class, () -> projects.create(server.project, server.alice,
                    new CreateProjectRequest("", "cobol", null)));
            assertThrows(ApiException.class, () -> projects.update(server.project,
                    new UpdateProjectRequest("API", "cobol", null, null, null, null, null)));
            List<String> messages = recorder.spans().stream().flatMap(span -> span.getEvents().stream())
                    .map(event -> event.getAttributes().get(AttributeKey.stringKey("exception.message"))).toList();
            assertEquals(List.of("Invalid framework received: cobol", "Invalid framework received in batch create: cobol"), messages);
        }
    }

    @Test
    void settingsThatAreAbsentStay() {
        projects.update(server.project,
                new UpdateProjectRequest("API", "gin", false, List.of("/health"), null, List.of("Leak"), List.of()));
        Project project = projects.update(server.project,
                new UpdateProjectRequest("API 2", "gin", null, null, List.of("team"), null, null));
        assertEquals("API 2", project.name());
        assertEquals(List.of(false, List.of("/health"), List.of("team"), List.of("leak"), List.of()),
                List.of(project.dropHealthyHealthchecks(), project.healthcheckPaths(), project.profileLabelAllowlist(),
                        project.aiFlaggedTerms(), project.aiFlaggedLanguages()));
        assertEquals(project, projects.list(server.alice).getFirst().project());
    }

    @Test
    void aBatchTakesTheProjectsThatExist() {
        List<NewProject> wanted = List.of(new NewProject(" HS API ", "gin"), new NewProject("Web", "react"));
        assertEquals(List.of("existing", "created"), statuses(projects.createAll(server.organization, server.alice, wanted)));
        assertEquals(List.of("existing", "existing"), statuses(projects.createAll(server.organization, server.alice, wanted)));
        ApiException refusal = assertThrows(ApiException.class, () -> projects.createAll(server.organization, server.alice,
                List.of(new NewProject("Other", "gin"), new NewProject("Web", "svelte"))));
        assertEquals("Project Web already exists with framework react; requested svelte", refusal.getMessage());
    }

    private static List<String> statuses(List<ProjectBatch.Result> results) {
        return results.stream().map(ProjectBatch.Result::status).toList();
    }
}
