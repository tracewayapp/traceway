package com.tracewayapp.traceway.services.oncall;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.dto.oncall.OncallNowResponse;
import com.tracewayapp.traceway.dto.oncall.OncallNowResponse.ScheduleOnCall;
import com.tracewayapp.traceway.dto.oncall.OncallNowResponse.TeamOnCall;
import com.tracewayapp.traceway.dto.oncall.OncallUserResponse;
import com.tracewayapp.traceway.dto.oncall.ProjectOncallResponse;
import com.tracewayapp.traceway.dto.oncall.TeamResponse;
import com.tracewayapp.traceway.dto.oncall.TeamSummaryResponse;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.accounts.OrganizationMember;
import com.tracewayapp.traceway.models.oncall.Layer;
import com.tracewayapp.traceway.models.oncall.OncallOverride;
import com.tracewayapp.traceway.models.oncall.OncallSchedule;
import com.tracewayapp.traceway.models.oncall.ScheduleDefinition;
import com.tracewayapp.traceway.models.oncall.Shift;
import com.tracewayapp.traceway.models.oncall.Team;
import com.tracewayapp.traceway.models.oncall.TeamWithCounts;
import com.tracewayapp.traceway.repositories.transactional.OrganizationRepository;
import com.tracewayapp.traceway.repositories.transactional.ScheduleRepository;
import com.tracewayapp.traceway.repositories.transactional.TeamRepository;
import com.tracewayapp.traceway.util.TimeZones;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/** Who is on call, resolved from the stored schedules and limited to current members of the organization. */
@Service
public class OncallService {
    private final OrganizationRepository organizationRepository;
    private final ScheduleRepository scheduleRepository;
    private final TeamRepository teamRepository;

    OncallService(OrganizationRepository organizationRepository, ScheduleRepository scheduleRepository,
            TeamRepository teamRepository) {
        this.organizationRepository = organizationRepository;
        this.scheduleRepository = scheduleRepository;
        this.teamRepository = teamRepository;
    }

    static ZoneId zone(OncallSchedule schedule) {
        ZoneId zone = TimeZones.loadLocation(schedule.timezone());
        return zone == null ? ZoneOffset.UTC : zone;
    }

    public Map<Integer, OrganizationMember> members(int organizationId) {
        return organizationRepository.getMembersWithDetails(organizationId).stream()
                .collect(Collectors.toMap(OrganizationMember::id, Function.identity()));
    }

    /** Nobody when the schedule is gone, so a dangling reference never stops an escalation. */
    Optional<Integer> onCallForSchedule(int scheduleId, Instant at) {
        return scheduleRepository.findById(scheduleId).flatMap(schedule -> resolve(schedule, at)
                .filter(members(schedule.organizationId())::containsKey));
    }

    private Optional<Integer> resolve(OncallSchedule schedule, Instant at) {
        ScheduleDefinition def;
        try {
            def = Definitions.schedule(schedule.definition());
        } catch (InvalidException e) {
            // Failing here would retry the page forever; the other targets and levels must still run.
            Log.error("schedule " + schedule.id() + " definition no longer parses, resolving to nobody on call", e);
            return Optional.empty();
        }
        List<OncallOverride> overrides = scheduleRepository.overrides(schedule.id(), at, at.plusNanos(1));
        return ScheduleResolver.at(def, zone(schedule), overrides, at);
    }

    /** The team that owns a project and who is on call on any of its schedules, each person once. */
    public ProjectOncallResponse forProject(UUID projectId) {
        Team team = teamRepository.findTeamForProject(projectId).orElse(null);
        if (team == null) {
            return ProjectOncallResponse.NO_TEAM;
        }
        Instant now = Instant.now();
        Map<Integer, OrganizationMember> members = members(team.organizationId());
        List<ProjectOncallResponse.Schedule> schedules = new ArrayList<>();
        Set<OrganizationMember> onCall = new LinkedHashSet<>();
        for (OncallSchedule schedule : scheduleRepository.listByTeam(team.id())) {
            schedules.add(new ProjectOncallResponse.Schedule(schedule.id(), schedule.name()));
            resolve(schedule, now).map(members::get).ifPresent(onCall::add);
        }
        return new ProjectOncallResponse.Owned(TeamResponse.of(team), schedules,
                onCall.stream().map(OncallUserResponse::of).toList());
    }

    /** Who is on call on each schedule of the organization's teams, and who takes over in the next weeks. */
    public OncallNowResponse now(int organizationId) {
        Instant now = Instant.now();
        Map<Integer, List<OncallSchedule>> schedules = scheduleRepository.listByOrganization(organizationId).stream()
                .collect(Collectors.groupingBy(OncallSchedule::teamId));
        Map<Integer, OrganizationMember> members = members(organizationId);
        Map<Integer, List<OncallOverride>> overrides = scheduleRepository
                .overridesOfOrganization(organizationId, now, now.plus(ScheduleResolver.LOOKAHEAD)).stream()
                .collect(Collectors.groupingBy(OncallOverride::scheduleId));
        List<TeamOnCall> teams = new ArrayList<>();
        for (TeamWithCounts team : teamRepository.listByOrganization(organizationId)) {
            List<ScheduleOnCall> onCall = new ArrayList<>();
            for (OncallSchedule schedule : schedules.getOrDefault(team.id(), List.of())) {
                try {
                    onCall.add(now(schedule, overrides.getOrDefault(schedule.id(), List.of()), members, now));
                } catch (InvalidException e) {
                    Log.error("stored definition of schedule " + schedule.id() + " failed to parse", e);
                }
            }
            teams.add(new TeamOnCall(TeamSummaryResponse.of(team), onCall));
        }
        return new OncallNowResponse(teams);
    }

    private static ScheduleOnCall now(OncallSchedule schedule, List<OncallOverride> overrides,
            Map<Integer, OrganizationMember> members, Instant now) throws InvalidException {
        ScheduleResolver.CurrentAndNext shifts = ScheduleResolver.currentAndNext(Definitions.schedule(schedule.definition()),
                zone(schedule), overrides, now);
        Shift current = shifts.current();
        OncallUserResponse onCall = user(members, current);
        OncallUserResponse next = user(members, shifts.next());
        return new ScheduleOnCall(schedule.id(), schedule.name(), onCall == null ? List.of() : List.of(onCall),
                current == null ? null : current.end(), next, next == null ? null : shifts.next().start());
    }

    /** Null without a shift, and for somebody who left the organization. */
    private static @Nullable OncallUserResponse user(Map<Integer, OrganizationMember> members, @Nullable Shift shift) {
        OrganizationMember member = shift == null ? null : members.get(shift.userId());
        return member == null ? null : OncallUserResponse.of(member);
    }

    /**
     * Takes a removed member out of the organization's teams, overrides and schedule layers. A layer left without members
     * goes with them, so stored definitions stay valid.
     */
    public void removeMember(int organizationId, int userId) {
        scheduleRepository.deleteOverridesOfUser(organizationId, userId);
        for (OncallSchedule schedule : scheduleRepository.listByOrganization(organizationId)) {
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
            scheduleRepository.update(schedule.withDefinition(RawJson.of(new ScheduleDefinition(def.schemaVersion(), layers))));
        }
        teamRepository.removeUserFromOrgTeams(organizationId, userId);
    }
}
