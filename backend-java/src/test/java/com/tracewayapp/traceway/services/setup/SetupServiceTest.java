package com.tracewayapp.traceway.services.setup;

import com.tracewayapp.traceway.dto.setup.PlannedProject;
import com.tracewayapp.traceway.dto.setup.SetupDraft;
import com.tracewayapp.traceway.dto.setup.SetupPlan;
import com.tracewayapp.traceway.dto.setup.SetupPlanStatusResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.repositories.transactional.OrganizationRepository;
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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ExtendWith(ClosesDatabases.class)
class SetupServiceTest {
    private static final String URL = "https://traceway.example";

    private TestServer server;
    private SetupService setup;

    @BeforeEach
    void start(@TempDir Path directory) throws Exception {
        server = new TestServer(directory, Map.of());
        setup = server.parts.get(SetupService.class);
    }

    /** Alice's agent proposes a project; answers the id of the plan. */
    private String propose(String project) {
        PlannedProject planned = new PlannedProject(project, "react", "", "", "", "", "", "", null);
        setup.submit(server.organization, server.alice, new SetupPlan(List.of(planned)));
        return draft().id();
    }

    private SetupDraft draft() {
        return setup.draft(server.organization, server.bob, URL).orElseThrow();
    }

    private SetupPlanStatusResponse status() {
        return setup.status(server.organization, server.alice, URL);
    }

    @Test
    void anApprovedPlanCreatesItsProjects() {
        assertEquals(new SetupPlanStatusResponse(null, null, "none"), status());
        String id = propose(" Shop ");
        assertEquals("pending", status().status());
        assertEquals("Shop", draft().payload().projects().getFirst().name());
        assertEquals(List.of("created"), setup.approve(id, server.bob).stream().map(result -> result.status()).toList());
        assertEquals("approved", status().status());
        assertEquals("Shop", status().projects().getFirst().name());
        assertEquals(409, assertThrows(ApiException.class, () -> setup.approve(id, server.bob)).status());
    }

    @Test
    void theAgentLearnsWhyItsPlanWasRejected() {
        String id = propose("Shop");
        String tooLong = "y".repeat(501);
        assertEquals(422, assertThrows(ApiException.class, () -> setup.reject(id, server.bob, tooLong)).status());
        setup.reject(id, server.bob, " Not now ");
        assertEquals(new SetupPlanStatusResponse(null, "Not now", "rejected"), status());
        assertFalse(propose("Other").equals(id), "a new plan takes the place of the rejected one");
        assertEquals("pending", status().status());
    }

    @Test
    void onlyWritersDecide() {
        String id = propose("Shop");
        server.parts.get(OrganizationRepository.class).updateUserRole(server.organization, server.bob, "readonly");
        assertEquals(403, assertThrows(ApiException.class, () -> setup.approve(id, server.bob)).status());
        assertEquals(404, assertThrows(ApiException.class, () -> setup.approve("unknown", server.bob)).status());
        assertTrue(status().status().equals("pending"));
    }
}
