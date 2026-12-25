package com.tracewayapp.traceway.services.oncall;

import com.tracewayapp.traceway.dto.oncall.EscalationPolicyRequest;
import com.tracewayapp.traceway.dto.oncall.ScheduleRequest;
import com.tracewayapp.traceway.dto.oncall.TeamDetailResponse;
import com.tracewayapp.traceway.dto.oncall.TeamRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.oncall.EscalationPolicy;
import com.tracewayapp.traceway.models.oncall.OncallSchedule;
import com.tracewayapp.traceway.models.oncall.Team;
import com.tracewayapp.traceway.services.notifications.ClosesDatabases;
import com.tracewayapp.traceway.services.notifications.TestServer;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ExtendWith(ClosesDatabases.class)
class TeamServiceTest {
    private TestServer server;
    private TeamService teams;

    @BeforeEach
    void start(@TempDir Path directory) throws Exception {
        server = new TestServer(directory, Map.of());
        teams = server.parts.get(TeamService.class);
    }

    private static void refused(String message, Executable call) {
        ApiException refusal = assertThrows(ApiException.class, call);
        assertEquals(message, refusal.getMessage());
        assertEquals(422, refusal.status());
    }

    @Test
    void aRefusedListChangesNothing() {
        Team team = teams.create(server.organization, new TeamRequest("Core", "", List.of(server.alice), List.of(server.project)));
        refused("The same member is listed twice.", () -> teams.update(server.organization, team.id(),
                () -> new TeamRequest("Renamed", "", List.of(server.bob, server.bob), null)));
        refused("Every team member must be a member of the organization.",
                () -> teams.setMembers(server.organization, team.id(), () -> List.of(server.bob, 9999)));
        TeamDetailResponse stored = teams.list(server.organization).getFirst();
        assertEquals("Core", stored.team().name());
        assertEquals(List.of(server.alice), stored.members().stream().map(TeamDetailResponse.Member::userId).toList());
    }

    @Test
    void anUpdateWithoutListsKeepsThem() {
        Team team = teams.create(server.organization, new TeamRequest("Core", "", List.of(server.alice), List.of(server.project)));
        teams.update(server.organization, team.id(), () -> new TeamRequest("Renamed", "", null, null));
        TeamDetailResponse stored = teams.list(server.organization).getFirst();
        assertEquals("Renamed", stored.team().name());
        assertEquals(1, stored.members().size());
        assertEquals(1, stored.projects().size());
    }

    @Test
    void aProjectHasOneTeam() {
        teams.create(server.organization, new TeamRequest("Core", "", null, List.of(server.project)));
        refused("The project \"HS API\" is already owned by another team.",
                () -> teams.create(server.organization, new TeamRequest("Web", "", null, List.of(server.project))));
        assertEquals(1, teams.list(server.organization).size());
    }

    @Test
    void whatAPolicyPagesCannotBeDeleted() {
        ScheduleService schedules = server.parts.get(ScheduleService.class);
        EscalationPolicyService policies = server.parts.get(EscalationPolicyService.class);
        Team team = teams.create(server.organization, new TeamRequest("Core", "", List.of(server.alice), null));
        OncallSchedule schedule = schedules.create(server.organization, server.alice, new ScheduleRequest(team.id(), "Primary", "", "",
                new RawJson("{\"schemaVersion\":1,\"layers\":[]}")));
        EscalationPolicy policy = policies.create(server.organization, server.alice, new EscalationPolicyRequest("Pages",
                new RawJson("{\"schemaVersion\":1,\"repeatCount\":0,\"steps\":[{\"delayMinutes\":5,\"targets\":"
                        + "[{\"type\":\"schedule\",\"id\":" + schedule.id() + "}]}]}")));
        refused("This schedule is used by escalation policy(ies): Pages. Remove those steps first.",
                () -> schedules.delete(server.organization, schedule.id()));
        refused("Deleting this team would delete schedules used by escalation policy(ies): Pages. Remove those steps first.",
                () -> teams.delete(server.organization, team.id()));
        policies.delete(server.organization, policy.id());
        teams.delete(server.organization, team.id());
        assertTrue(schedules.list(server.organization).isEmpty());
    }
}
