package com.tracewayapp.traceway.services.setup;

import com.tracewayapp.traceway.dto.projects.BatchProjectResponse;
import com.tracewayapp.traceway.dto.projects.NewProject;
import com.tracewayapp.traceway.dto.setup.SetupDraft;
import com.tracewayapp.traceway.dto.setup.SetupPlan;
import com.tracewayapp.traceway.dto.setup.SetupPlanStatusResponse;
import com.tracewayapp.traceway.dto.setup.SetupSessionResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.models.accounts.Organization;
import com.tracewayapp.traceway.models.accounts.User;
import com.tracewayapp.traceway.models.setup.StoredSetupPlan;
import com.tracewayapp.traceway.repositories.transactional.OrganizationRepository;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import com.tracewayapp.traceway.repositories.transactional.SetupPlanRepository;
import com.tracewayapp.traceway.repositories.transactional.UserRepository;
import com.tracewayapp.traceway.services.accounts.OrganizationRoles;
import com.tracewayapp.traceway.services.projects.ProjectBatch;
import com.tracewayapp.traceway.util.Strings;
import com.tracewayapp.traceway.util.TextFormat;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;

/**
 * Setup by a coding agent: the agent proposes projects with its setup token, a member approves them in the dashboard, which
 * creates them, and the agent reads the tokens it then writes into the code.
 */
@Service
public class SetupService {
    private static final int MAX_REASON_LENGTH = 500;
    private static final TypeReference<List<PlanResult>> RESULTS = new TypeReference<>() {};

    private final OrganizationRepository organizationRepository;
    private final UserRepository userRepository;
    private final ProjectRepository projectRepository;
    private final SetupPlanRepository setupPlanRepository;
    private final OrganizationRoles organizationRoles;
    private final ProjectBatch projectBatch;

    SetupService(OrganizationRepository organizationRepository, UserRepository userRepository,
            ProjectRepository projectRepository, SetupPlanRepository setupPlanRepository, OrganizationRoles organizationRoles,
            ProjectBatch projectBatch) {
        this.organizationRepository = organizationRepository;
        this.userRepository = userRepository;
        this.projectRepository = projectRepository;
        this.setupPlanRepository = setupPlanRepository;
        this.organizationRoles = organizationRoles;
        this.projectBatch = projectBatch;
    }

    /** What an approved plan stores: which projects it stands for, and whether it created them. */
    private record PlanResult(UUID id, String status) {}

    /** @param userId whose token the agent has */
    @Transactional
    public SetupSessionResponse session(int organizationId, int userId, String backendUrl) {
        Organization organization = organizationRepository.findById(organizationId).orElseThrow(() -> ApiException.empty(401));
        User user = userRepository.findById(userId).orElseThrow(() -> ApiException.empty(401));
        return new SetupSessionResponse(organizationId, organization.name(), user.email(), backendUrl,
                projectRepository.findByOrganizationId(organizationId).stream()
                        .map(SetupSessionResponse.ExistingProject::of).toList());
    }

    /** Proposes a plan, in place of the one before. */
    @Transactional
    public void submit(int organizationId, int userId, SetupPlan plan) {
        String checked = Json.encodeString(SetupPlanRules.checked(plan));
        setupPlanRepository.replace(UUID.randomUUID().toString(), userId, organizationId, checked);
    }

    /** What became of the last plan. */
    @Transactional
    public SetupPlanStatusResponse status(int organizationId, int userId, String backendUrl) {
        StoredSetupPlan plan = setupPlanRepository.findLatest(userId, organizationId).orElse(null);
        if (plan == null) {
            return new SetupPlanStatusResponse(null, null, "none");
        }
        return switch (plan.status()) {
            case "approved" -> new SetupPlanStatusResponse(projectsOf(plan, backendUrl), null, plan.status());
            case "rejected" -> new SetupPlanStatusResponse(null, plan.rejectReason(), plan.status());
            default -> new SetupPlanStatusResponse(null, null, "pending");
        };
    }

    /** The projects of a decided plan as they are now, without those deleted since. */
    private List<BatchProjectResponse> projectsOf(StoredSetupPlan plan, String backendUrl) {
        if (plan.result().isEmpty()) {
            return List.of();
        }
        return Json.decode(plan.result().getBytes(StandardCharsets.UTF_8), RESULTS).stream()
                .flatMap(result -> projectRepository.findById(result.id()).stream()
                        .map(project -> BatchProjectResponse.of(project, result.status(), backendUrl)))
                .toList();
    }

    /** The plan a member of the organization should look at. */
    @Transactional
    public Optional<SetupDraft> draft(int organizationId, int userId, String backendUrl) {
        organizationRoles.requireWriter(organizationId, userId);
        return setupPlanRepository.findReviewable(organizationId).map(plan -> new SetupDraft(plan.id(), plan.status(),
                planOf(plan), plan.createdAt(), plan.email(), plan.rejectReason(), backendUrl,
                plan.status().equals("approved") ? projectsOf(plan, backendUrl) : List.of()));
    }

    private static SetupPlan planOf(StoredSetupPlan stored) {
        return Json.decode(stored.payload(), SetupPlan.class);
    }

    /** Creates the projects of a plan. */
    @Transactional
    public List<ProjectBatch.Result> approve(String id, int userId) {
        StoredSetupPlan plan = undecided(id, userId);
        List<NewProject> wanted = planOf(plan).projects().stream()
                .map(project -> new NewProject(project.name(), project.framework())).toList();
        List<ProjectBatch.Result> created = projectBatch.create(plan.organizationId(), userId, wanted);
        decide(plan, "approved", "", Json.encodeString(created.stream()
                .map(result -> new PlanResult(result.project().id(), result.status())).toList()), userId);
        return created;
    }

    @Transactional
    public void reject(String id, int userId, String reason) {
        StoredSetupPlan plan = undecided(id, userId);
        String trimmed = Strings.trimSpace(reason);
        if (TextFormat.runeCount(trimmed) > MAX_REASON_LENGTH) {
            throw ApiException.invalid("Reason must be 500 characters or fewer");
        }
        decide(plan, "rejected", trimmed, "", userId);
    }

    private StoredSetupPlan undecided(String id, int userId) {
        StoredSetupPlan plan = setupPlanRepository.findById(id).orElseThrow(() -> ApiException.notFound("Proposal not found"));
        organizationRoles.requireWriter(plan.organizationId(), userId);
        if (!plan.status().equals("pending")) {
            throw alreadyDecided();
        }
        return plan;
    }

    private void decide(StoredSetupPlan plan, String status, String reason, String result, int userId) {
        if (setupPlanRepository.decide(plan.id(), status, reason, result, userId, Instant.now()) == 0) {
            throw alreadyDecided();
        }
    }

    private static ApiException alreadyDecided() {
        return ApiException.conflict("This proposal was already decided");
    }
}
