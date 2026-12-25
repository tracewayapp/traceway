package com.tracewayapp.traceway.services.oncall;

import com.tracewayapp.traceway.dto.oncall.TeamDetailResponse;
import com.tracewayapp.traceway.dto.oncall.TeamRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.accounts.OrganizationMember;
import com.tracewayapp.traceway.models.oncall.OncallSchedule;
import com.tracewayapp.traceway.models.oncall.StepTarget;
import com.tracewayapp.traceway.models.oncall.Team;
import com.tracewayapp.traceway.models.oncall.TeamMemberWithUser;
import com.tracewayapp.traceway.models.oncall.TeamProjectRow;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.repositories.transactional.OrganizationRepository;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import com.tracewayapp.traceway.repositories.transactional.ScheduleRepository;
import com.tracewayapp.traceway.repositories.transactional.TeamRepository;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** What admins do with the teams of an organization, their ordered members and the projects they own. */
@Service
public class TeamService {
    private final TeamRepository teamRepository;
    private final ScheduleRepository scheduleRepository;
    private final OrganizationRepository organizationRepository;
    private final ProjectRepository projectRepository;
    private final Definitions definitions;

    TeamService(TeamRepository teamRepository, ScheduleRepository scheduleRepository,
            OrganizationRepository organizationRepository, ProjectRepository projectRepository, Definitions definitions) {
        this.teamRepository = teamRepository;
        this.scheduleRepository = scheduleRepository;
        this.organizationRepository = organizationRepository;
        this.projectRepository = projectRepository;
        this.definitions = definitions;
    }

    public List<TeamDetailResponse> list(int organizationId) {
        Map<Integer, List<TeamMemberWithUser>> members = teamRepository.listMembers(organizationId).stream()
                .collect(Collectors.groupingBy(TeamMemberWithUser::teamId));
        Map<Integer, List<TeamProjectRow>> projects = teamRepository.listProjects(organizationId).stream()
                .collect(Collectors.groupingBy(TeamProjectRow::teamId));
        return teamRepository.listByOrganization(organizationId).stream()
                .map(team -> TeamDetailResponse.of(team, members.getOrDefault(team.id(), List.of()),
                        projects.getOrDefault(team.id(), List.of()))).toList();
    }

    @Transactional
    public Team create(int organizationId, TeamRequest request) {
        requireFreeName(organizationId, 0, request.name());
        requireMembers(organizationId, request.memberUserIds());
        requireFreeProjects(organizationId, 0, request.projectIds());
        Team team = Team.created(organizationId, request.name(), request.description());
        team = team.withId(teamRepository.create(team));
        setLists(team.id(), request);
        return team;
    }

    /** @param body read once the team is found */
    @Transactional
    public Team update(int organizationId, int id, Supplier<TeamRequest> body) {
        Team team = get(organizationId, id);
        TeamRequest request = body.get();
        requireFreeName(organizationId, id, request.name());
        requireMembers(organizationId, request.memberUserIds());
        requireFreeProjects(organizationId, id, request.projectIds());
        Team edited = team.edited(request.name(), request.description());
        teamRepository.update(edited);
        setLists(id, request);
        return edited;
    }

    private void setLists(int teamId, TeamRequest request) {
        if (request.memberUserIds() != null) {
            teamRepository.setMembers(teamId, request.memberUserIds());
        }
        if (request.projectIds() != null) {
            teamRepository.setProjects(teamId, request.projectIds());
        }
    }

    /** Refused while an escalation policy pages the team or one of its schedules, which go with it. */
    @Transactional
    public void delete(int organizationId, int id) {
        get(organizationId, id);
        List<String> policies = definitions.policiesReferencing(organizationId, StepTarget.TEAM, Set.of(id));
        if (!policies.isEmpty()) {
            throw ApiException.invalid("This team is used by escalation policy(ies): " + String.join(", ", policies)
                    + ". Remove those steps first.");
        }
        Set<Integer> schedules = scheduleRepository.listByTeam(id).stream().map(OncallSchedule::id).collect(Collectors.toSet());
        policies = definitions.policiesReferencing(organizationId, StepTarget.SCHEDULE, schedules);
        if (!policies.isEmpty()) {
            throw ApiException.invalid("Deleting this team would delete schedules used by escalation policy(ies): "
                    + String.join(", ", policies) + ". Remove those steps first.");
        }
        teamRepository.delete(id);
    }

    /** @param userIds read once the team is found */
    @Transactional
    public void setMembers(int organizationId, int id, Supplier<List<Integer>> userIds) {
        get(organizationId, id);
        List<Integer> members = userIds.get();
        requireMembers(organizationId, members);
        teamRepository.setMembers(id, members);
    }

    /** @param projectIds read once the team is found */
    @Transactional
    public void setProjects(int organizationId, int id, Supplier<List<UUID>> projectIds) {
        get(organizationId, id);
        List<UUID> projects = projectIds.get();
        requireFreeProjects(organizationId, id, projects);
        teamRepository.setProjects(id, projects);
    }

    private Team get(int organizationId, int id) {
        return teamRepository.findById(id).filter(team -> team.organizationId() == organizationId)
                .orElseThrow(() -> ApiException.notFound("Team not found"));
    }

    private void requireFreeName(int organizationId, int teamId, String name) {
        if (teamRepository.findByName(organizationId, name).filter(team -> team.id() != teamId).isPresent()) {
            throw ApiException.invalid("A team with this name already exists.");
        }
    }

    private void requireMembers(int organizationId, @Nullable List<Integer> userIds) {
        if (userIds == null) {
            return;
        }
        Set<Integer> members = organizationRepository.getMembersWithDetails(organizationId).stream().map(OrganizationMember::id)
                .collect(Collectors.toSet());
        Set<Integer> listed = new HashSet<>();
        for (Integer userId : userIds) {
            if (!members.contains(userId)) {
                throw ApiException.invalid("Every team member must be a member of the organization.");
            }
            if (!listed.add(userId)) {
                throw ApiException.invalid("The same member is listed twice.");
            }
        }
    }

    /** A project belongs to the organization and to at most one team. */
    private void requireFreeProjects(int organizationId, int teamId, @Nullable List<UUID> projectIds) {
        Set<UUID> listed = new HashSet<>();
        for (UUID projectId : Objects.requireNonNullElse(projectIds, List.<UUID>of())) {
            if (!listed.add(projectId)) {
                throw ApiException.invalid("The same project is listed twice.");
            }
            Project project = projectId == null ? null : projectRepository.findById(projectId)
                    .filter(found -> Objects.equals(found.organizationId(), organizationId)).orElse(null);
            if (project == null) {
                throw ApiException.invalid("Every project must belong to this organization.");
            }
            if (teamRepository.findProjectTeam(projectId).filter(owner -> owner.teamId() != teamId).isPresent()) {
                throw ApiException.invalid("The project \"" + project.name() + "\" is already owned by another team.");
            }
        }
    }
}
