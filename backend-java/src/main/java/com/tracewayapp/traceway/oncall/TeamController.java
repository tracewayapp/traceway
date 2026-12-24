package com.tracewayapp.traceway.oncall;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.tracewayapp.traceway.accounts.Models.OrganizationMember;
import com.tracewayapp.traceway.accounts.OrganizationRepository;
import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.oncall.OncallModels.OncallSchedule;
import com.tracewayapp.traceway.oncall.OncallModels.Team;
import com.tracewayapp.traceway.oncall.OncallModels.TeamMemberWithUser;
import com.tracewayapp.traceway.oncall.OncallModels.TeamProjectRow;
import com.tracewayapp.traceway.oncall.OncallModels.TeamWithCounts;
import com.tracewayapp.traceway.projects.Project;
import com.tracewayapp.traceway.projects.ProjectRepository;
import com.tracewayapp.traceway.util.GoFormat;
import com.tracewayapp.traceway.util.GoStrings;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.jdbi.v3.core.Handle;

/** {@code team.controller.go}: teams, their ordered members and the projects they own. */
@Singleton
final class TeamController {
    private final TeamRepository teamRepository;
    private final Definitions definitions;
    private final ScheduleRepository scheduleRepository;
    private final OrganizationRepository organizationRepository;
    private final ProjectRepository projectRepository;

    @Inject
    TeamController(TeamRepository teamRepository, Definitions definitions, ScheduleRepository scheduleRepository,
            OrganizationRepository organizationRepository, ProjectRepository projectRepository) {
        this.teamRepository = teamRepository;
        this.definitions = definitions;
        this.scheduleRepository = scheduleRepository;
        this.organizationRepository = organizationRepository;
        this.projectRepository = projectRepository;
    }

    record ProjectRef(UUID projectId, String name) {}

    record TeamResponse(@JsonUnwrapped TeamWithCounts team, List<TeamMemberWithUser> members, List<ProjectRef> projects) {}

    /** The lists are optional; when an update carries one, the whole edit applies together. */
    record TeamRequest(String name, String description, List<Integer> memberUserIds, List<UUID> projectIds) {}

    record MembersRequest(List<Integer> userIds) {}

    record ProjectsRequest(List<UUID> projectIds) {}

    void list(Ctx c) {
        Handle tx = Db.tx(c);
        int organizationId = AuthContext.organizationId(c);
        TeamRepository repo = teamRepository;
        Map<Integer, List<TeamMemberWithUser>> members = repo.listMembers(tx, organizationId).stream()
                .collect(Collectors.groupingBy(TeamMemberWithUser::teamId));
        Map<Integer, List<ProjectRef>> projects = repo.listProjects(tx, organizationId).stream()
                .collect(Collectors.groupingBy(TeamProjectRow::teamId,
                        Collectors.mapping(p -> new ProjectRef(p.projectId(), p.name()), Collectors.toList())));
        c.json(200, GoJson.h("teams", repo.listByOrganization(tx, organizationId).stream()
                .map(t -> new TeamResponse(t, members.getOrDefault(t.id(), List.of()), projects.getOrDefault(t.id(), List.of())))
                .toList()));
    }

    void create(Ctx c) {
        Handle tx = Db.tx(c);
        int organizationId = AuthContext.organizationId(c);
        TeamRequest request = Bodies.bind(c, TeamRequest.class, "Invalid request body");
        if (request == null) {
            return;
        }
        List<Integer> members = OncallModels.nz(request.memberUserIds);
        List<UUID> projects = OncallModels.nz(request.projectIds);
        String problem = nameProblem(tx, organizationId, request.name, 0)
                .or(() -> membersProblem(tx, organizationId, members))
                .or(() -> projectsProblem(tx, organizationId, 0, projects)).orElse(null);
        if (problem != null) {
            c.json(422, GoJson.error(problem));
            return;
        }
        TeamRepository repo = teamRepository;
        Instant now = Instant.now();
        int id = repo.create(tx, new Team(0, organizationId, request.name, request.description, now, now));
        if (!members.isEmpty()) {
            repo.setMembers(tx, id, members);
        }
        if (!projects.isEmpty()) {
            repo.setProjects(tx, id, projects);
        }
        c.json(201, new Team(id, organizationId, request.name, request.description, now, now));
    }

    void update(Ctx c) {
        Handle tx = Db.tx(c);
        int organizationId = AuthContext.organizationId(c);
        Team team = load(c, organizationId);
        TeamRequest request = team == null ? null : Bodies.bind(c, TeamRequest.class, "Invalid request body");
        if (request == null) {
            return;
        }
        String problem = nameProblem(tx, organizationId, request.name, team.id())
                .or(() -> request.memberUserIds == null ? Optional.empty()
                        : membersProblem(tx, organizationId, request.memberUserIds))
                .or(() -> request.projectIds == null ? Optional.empty()
                        : projectsProblem(tx, organizationId, team.id(), request.projectIds)).orElse(null);
        if (problem != null) {
            c.json(422, GoJson.error(problem));
            return;
        }
        TeamRepository repo = teamRepository;
        Team updated = new Team(team.id(), organizationId, request.name, request.description, team.createdAt(), Instant.now());
        repo.update(tx, updated);
        if (request.memberUserIds != null) {
            repo.setMembers(tx, team.id(), request.memberUserIds);
        }
        if (request.projectIds != null) {
            repo.setProjects(tx, team.id(), request.projectIds);
        }
        c.json(200, updated);
    }

    void delete(Ctx c) {
        Handle tx = Db.tx(c);
        int organizationId = AuthContext.organizationId(c);
        Team team = load(c, organizationId);
        if (team == null) {
            return;
        }
        List<String> policies = definitions.policiesReferencing(tx, organizationId, "team", Set.of(team.id()));
        if (!policies.isEmpty()) {
            c.json(422, GoJson.error("This team is used by escalation policy(ies): " + String.join(", ", policies)
                    + ". Remove those steps first."));
            return;
        }
        Set<Integer> schedules = scheduleRepository.listByTeam(tx, team.id()).stream().map(OncallSchedule::id)
                .collect(Collectors.toSet());
        policies = definitions.policiesReferencing(tx, organizationId, "schedule", schedules);
        if (!policies.isEmpty()) {
            c.json(422, GoJson.error("Deleting this team would delete schedules used by escalation policy(ies): "
                    + String.join(", ", policies) + ". Remove those steps first."));
            return;
        }
        teamRepository.delete(tx, team.id());
        c.json(200, GoJson.h("message", "Team deleted"));
    }

    void setMembers(Ctx c) {
        Handle tx = Db.tx(c);
        int organizationId = AuthContext.organizationId(c);
        Team team = load(c, organizationId);
        MembersRequest request = team == null ? null : Bodies.bind(c, MembersRequest.class, "Invalid request body");
        if (request == null) {
            return;
        }
        List<Integer> members = OncallModels.nz(request.userIds);
        String problem = membersProblem(tx, organizationId, members).orElse(null);
        if (problem != null) {
            c.json(422, GoJson.error(problem));
            return;
        }
        teamRepository.setMembers(tx, team.id(), members);
        c.json(200, GoJson.h("message", "Members updated"));
    }

    void setProjects(Ctx c) {
        Handle tx = Db.tx(c);
        int organizationId = AuthContext.organizationId(c);
        Team team = load(c, organizationId);
        ProjectsRequest request = team == null ? null : Bodies.bind(c, ProjectsRequest.class, "Invalid request body");
        if (request == null) {
            return;
        }
        List<UUID> projects = OncallModels.nz(request.projectIds);
        String problem = projectsProblem(tx, organizationId, team.id(), projects).orElse(null);
        if (problem != null) {
            c.json(422, GoJson.error(problem));
            return;
        }
        teamRepository.setProjects(tx, team.id(), projects);
        c.json(200, GoJson.h("message", "Projects updated"));
    }

    private Team load(Ctx c, int organizationId) {
        Integer id = GoFormat.atoi(c.param("teamId"));
        if (id == null) {
            c.json(400, GoJson.error("Invalid team ID"));
            return null;
        }
        Team team = teamRepository.findById(Db.tx(c), id).filter(t -> t.organizationId() == organizationId).orElse(null);
        if (team == null) {
            c.json(404, GoJson.error("Team not found"));
        }
        return team;
    }

    private Optional<String> nameProblem(Handle tx, int organizationId, String name, int teamId) {
        if (name.isEmpty()) {
            return Optional.of("A team name is required.");
        }
        if (GoStrings.utf8Length(name) > 100) {
            return Optional.of("The team name can be at most 100 characters.");
        }
        return teamRepository.findByName(tx, organizationId, name).filter(t -> t.id() != teamId)
                .map(t -> "A team with this name already exists.");
    }

    private Optional<String> membersProblem(Handle tx, int organizationId, List<Integer> userIds) {
        Set<Integer> members = organizationRepository.getMembersWithDetails(tx, organizationId).stream()
                .map(OrganizationMember::id).collect(Collectors.toSet());
        Set<Integer> seen = new HashSet<>();
        for (Integer userId : userIds) {
            if (!members.contains(userId)) {
                return Optional.of("Every team member must be a member of the organization.");
            }
            if (!seen.add(userId)) {
                return Optional.of("The same member is listed twice.");
            }
        }
        return Optional.empty();
    }

    /** A project belongs to the organization and to at most one team. */
    private Optional<String> projectsProblem(Handle tx, int organizationId, int teamId, List<UUID> projectIds) {
        Set<UUID> seen = new HashSet<>();
        for (UUID projectId : projectIds) {
            if (!seen.add(projectId)) {
                return Optional.of("The same project is listed twice.");
            }
            Project project = projectId == null ? null : projectRepository.findById(tx, projectId)
                    .filter(p -> Objects.equals(p.organizationId(), organizationId)).orElse(null);
            if (project == null) {
                return Optional.of("Every project must belong to this organization.");
            }
            if (teamRepository.findProjectTeam(tx, projectId).filter(t -> t.teamId() != teamId).isPresent()) {
                return Optional.of("The project \"" + project.name() + "\" is already owned by another team.");
            }
        }
        return Optional.empty();
    }
}
