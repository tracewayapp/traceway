package com.tracewayapp.traceway.oncall;

import com.tracewayapp.traceway.accounts.Models.OrganizationMember;
import com.tracewayapp.traceway.accounts.OrganizationRepository;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.oncall.OncallModels.Layer;
import com.tracewayapp.traceway.oncall.OncallModels.OncallOverride;
import com.tracewayapp.traceway.oncall.OncallModels.OncallSchedule;
import com.tracewayapp.traceway.oncall.OncallModels.ScheduleDefinition;
import com.tracewayapp.traceway.oncall.OncallModels.Team;
import com.tracewayapp.traceway.util.GoTime;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.jdbi.v3.core.Handle;

/** Who is on call, resolved from the stored schedules and limited to current members of the organization. */
@Singleton
public final class OncallService {
    private final OrganizationRepository organizationRepository;
    private final ScheduleRepository scheduleRepository;
    private final TeamRepository teamRepository;

    @Inject
    OncallService(OrganizationRepository organizationRepository, ScheduleRepository scheduleRepository,
            TeamRepository teamRepository) {
        this.organizationRepository = organizationRepository;
        this.scheduleRepository = scheduleRepository;
        this.teamRepository = teamRepository;
    }

    public record ScheduleRef(int id, String name) {}

    public record OncallUser(int userId, String name, String email) {}

    /** The team owning a project and who is on call for it right now. */
    public record ProjectOnCall(Team team, List<ScheduleRef> schedules, List<OncallUser> oncall) {}

    static ZoneId zone(OncallSchedule schedule) {
        ZoneId zone = GoTime.loadLocation(schedule.timezone());
        return zone == null ? ZoneOffset.UTC : zone;
    }

    Map<Integer, OrganizationMember> members(Handle tx, int organizationId) {
        return organizationRepository.getMembersWithDetails(tx, organizationId).stream()
                .collect(Collectors.toMap(OrganizationMember::id, Function.identity()));
    }

    /** Nobody when the schedule is gone, so a dangling reference never stops an escalation. */
    Optional<Integer> onCallForSchedule(Handle tx, int scheduleId, Instant at) {
        return scheduleRepository.findById(tx, scheduleId).flatMap(schedule -> resolve(tx, schedule, at)
                .filter(members(tx, schedule.organizationId())::containsKey));
    }

    private Optional<Integer> resolve(Handle tx, OncallSchedule schedule, Instant at) {
        ScheduleDefinition def;
        try {
            def = Definitions.schedule(schedule.definition());
        } catch (InvalidException e) {
            // Failing here would retry the page forever; the other targets and levels must still run.
            Log.error("schedule " + schedule.id() + " definition no longer parses, resolving to nobody on call", e);
            return Optional.empty();
        }
        List<OncallOverride> overrides = scheduleRepository.overrides(tx, schedule.id(), at, at.plusNanos(1));
        return ScheduleResolver.at(def, zone(schedule), overrides, at);
    }

    /** The owning team's current on-call over all of its schedules; empty when no team owns the project. */
    public Optional<ProjectOnCall> onCallForProject(Handle tx, UUID projectId, Instant at) {
        Team team = teamRepository.findTeamForProject(tx, projectId).orElse(null);
        if (team == null) {
            return Optional.empty();
        }
        Map<Integer, OrganizationMember> members = members(tx, team.organizationId());
        List<ScheduleRef> refs = new ArrayList<>();
        List<OncallUser> users = new ArrayList<>();
        Set<Integer> seen = new HashSet<>();
        for (OncallSchedule schedule : scheduleRepository.listByTeam(tx, team.id())) {
            refs.add(new ScheduleRef(schedule.id(), schedule.name()));
            resolve(tx, schedule, at).map(members::get).filter(m -> seen.add(m.id()))
                    .ifPresent(m -> users.add(new OncallUser(m.id(), m.name(), m.email())));
        }
        return Optional.of(new ProjectOnCall(team, refs, users));
    }

    /**
     * Takes a removed member out of the organization's teams, overrides and schedule layers. A layer left without members
     * goes with them, so stored definitions stay valid.
     */
    void removeMember(Handle tx, int organizationId, int userId) {
        ScheduleRepository repo = scheduleRepository;
        repo.deleteOverridesOfUser(tx, organizationId, userId);
        for (OncallSchedule schedule : repo.listByOrganization(tx, organizationId)) {
            ScheduleDefinition def;
            try {
                def = Definitions.schedule(schedule.definition());
            } catch (InvalidException e) {
                Log.error("cannot scrub user " + userId + " from schedule " + schedule.id(), e);
                continue;
            }
            if (def.layers().stream().noneMatch(l -> l.userIds().contains(userId))) {
                continue;
            }
            List<Layer> layers = def.layers().stream()
                    .map(l -> l.withUserIds(l.userIds().stream().filter(id -> id != userId).toList()))
                    .filter(l -> !l.userIds().isEmpty()).toList();
            repo.update(tx, schedule.withDefinition(RawJson.of(new ScheduleDefinition(def.schemaVersion(), layers)), Instant.now()));
        }
        teamRepository.removeUserFromOrgTeams(tx, organizationId, userId);
    }
}
