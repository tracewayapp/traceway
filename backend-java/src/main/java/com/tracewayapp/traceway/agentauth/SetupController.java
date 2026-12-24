package com.tracewayapp.traceway.agentauth;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.type.TypeReference;
import com.tracewayapp.traceway.accounts.Models.Organization;
import com.tracewayapp.traceway.accounts.OrganizationRepository;
import com.tracewayapp.traceway.agentauth.SetupPlanRepository.SetupPlanRow;
import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.binding.Binder;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.projects.InstanceUrl;
import com.tracewayapp.traceway.projects.ProjectBatch;
import com.tracewayapp.traceway.projects.ProjectController.BatchProjectInput;
import com.tracewayapp.traceway.projects.ProjectController.BatchProjectResponseItem;
import com.tracewayapp.traceway.projects.ProjectController;
import com.tracewayapp.traceway.projects.ProjectRepository;
import com.tracewayapp.traceway.util.GoFormat;
import com.tracewayapp.traceway.util.GoStrings;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * {@code setup.controller.go}: a setup agent reads its session and proposes a plan with a setup token; a member
 * reviews the draft in the dashboard, and approving it creates the projects whose tokens the agent then reads.
 */
@Singleton
final class SetupController {
    private final OrganizationRepository organizationRepository;
    private final ProjectRepository projectRepository;
    private final SetupPlanRepository setupPlanRepository;
    private final InstanceUrl instanceUrl;
    private final ProjectController projectController;
    private final ProjectBatch projectBatch;

    @Inject
    SetupController(OrganizationRepository organizationRepository, ProjectRepository projectRepository,
            SetupPlanRepository setupPlanRepository, InstanceUrl instanceUrl, ProjectController projectController,
            ProjectBatch projectBatch) {
        this.organizationRepository = organizationRepository;
        this.projectRepository = projectRepository;
        this.setupPlanRepository = setupPlanRepository;
        this.instanceUrl = instanceUrl;
        this.projectController = projectController;
        this.projectBatch = projectBatch;
    }

    record SessionProject(UUID id, String name, String framework) {}

    /** {@code SetupSessionResponse}. */
    record SessionResponse(int organizationId, String organizationName, String email, String backendUrl, List<SessionProject> projects) {}

    /** {@code SetupDraftResponse}. */
    record DraftResponse(String id, String status, SetupPlan payload, Instant createdAt, String requestedByEmail,
                         @OmitEmpty String rejectReason, String backendUrl, @OmitEmpty List<BatchProjectResponseItem> projects) {}

    /** What an approved plan stores: which projects it stands for and whether it created them. */
    record PlanResult(UUID id, String status) {}

    void getSession(Ctx c) {
        Handle tx = Db.tx(c);
        int organizationId = SetupAuth.organizationId(c);
        Organization org = organizationRepository.findById(tx, organizationId).orElse(null);
        if (org == null) {
            c.abortWithStatus(401);
            return;
        }
        List<SessionProject> projects = projectRepository.findByOrganizationId(tx, organizationId).stream()
                .map(p -> new SessionProject(p.id(), p.name(), p.framework())).toList();
        c.json(200, new SessionResponse(organizationId, org.name(), AuthContext.userEmail(c), instanceUrl.of(c), projects));
    }

    void submitPlan(Ctx c) {
        SetupPlan plan;
        try {
            plan = c.bindJson(SetupPlan.class).normalized();
        } catch (Binder.BindException e) {
            Bodies.rejectBindError(c, e, "Invalid request body");
            return;
        } catch (SetupPlan.InvalidPlanException e) {
            c.json(422, GoJson.error(e.getMessage()));
            return;
        }
        setupPlanRepository.replace(Db.tx(c), UUID.randomUUID().toString(), AuthContext.userId(c),
                SetupAuth.organizationId(c), GoJson.encodeString(plan));
        c.json(200, GoJson.h("status", "pending"));
    }

    void getPlan(Ctx c) throws IOException {
        SetupPlanRow plan = setupPlanRepository.findLatest(Db.tx(c), AuthContext.userId(c), SetupAuth.organizationId(c))
                .orElse(null);
        String status = plan == null ? "none" : plan.status();
        c.json(200, switch (status) {
            case "approved" -> GoJson.h("status", status, "projects", approvedProjects(c, plan));
            case "rejected" -> GoJson.h("status", status, "reason", plan.rejectReason());
            default -> GoJson.h("status", plan == null ? status : "pending");
        });
    }

    /** The plan's projects as they are now; ones deleted since are left out. */
    private List<BatchProjectResponseItem> approvedProjects(Ctx c, SetupPlanRow plan) throws IOException {
        List<BatchProjectResponseItem> items = new ArrayList<>();
        if (plan.result().isEmpty()) {
            return items;
        }
        String url = instanceUrl.of(c);
        for (PlanResult r : GoJson.decode(plan.result().getBytes(StandardCharsets.UTF_8), new TypeReference<List<PlanResult>>() {})) {
            projectRepository.findById(Db.tx(c), r.id()).ifPresent(p -> items.add(ProjectBatch.item(p, r.status(), url)));
        }
        return items;
    }

    void listDraft(Ctx c) throws IOException {
        Integer organizationId = GoFormat.atoi(c.query("organizationId"));
        if (organizationId == null) {
            c.json(400, GoJson.error("organizationId is required"));
            return;
        }
        Handle tx = Db.tx(c);
        if (!projectController.requireOrgWrite(c, tx, organizationId)) {
            return;
        }
        SetupPlanRow plan = setupPlanRepository.findReviewable(tx, organizationId).orElse(null);
        DraftResponse draft = plan == null ? null : new DraftResponse(plan.id(), plan.status(),
                GoJson.decode(plan.payload(), SetupPlan.class), plan.createdAt(), plan.email(), plan.rejectReason(),
                instanceUrl.of(c), plan.status().equals("approved") ? approvedProjects(c, plan) : List.of());
        c.json(200, GoJson.h("draft", draft));
    }

    void approveDraft(Ctx c) throws Exception {
        SetupPlanRow plan = decidablePlan(c);
        if (plan == null) {
            return;
        }
        Handle tx = Db.tx(c);
        int userId = AuthContext.userId(c);
        List<BatchProjectInput> inputs = GoJson.decode(plan.payload(), SetupPlan.class).projects().stream()
                .map(p -> new BatchProjectInput(p.name(), p.framework())).toList();
        List<ProjectBatch.Result> results;
        try {
            results = projectBatch.create(tx, plan.organizationId(), userId, inputs);
        } catch (ProjectBatch.RejectedException e) {
            c.json(422, GoJson.error(e.getMessage()));
            return;
        }
        String stored = GoJson.encodeString(results.stream().map(r -> new PlanResult(r.project().id(), r.status())).toList());
        if (setupPlanRepository.decide(tx, plan.id(), "approved", "", stored, userId, Instant.now()) == 0) {
            alreadyDecided(c);
            return;
        }
        projectBatch.cacheOnCommit(c, results);
        c.json(200, GoJson.h("projects", projectBatch.response(c, results)));
    }

    void rejectDraft(Ctx c) throws IOException {
        SetupPlanRow plan = decidablePlan(c);
        if (plan == null) {
            return;
        }
        String reason = GoStrings.trimSpace(rejectReason(c.body()));
        if (GoFormat.runeCount(reason) > 500) {
            c.json(422, GoJson.error("Reason must be 500 characters or fewer"));
            return;
        }
        if (setupPlanRepository.decide(Db.tx(c), plan.id(), "rejected", reason, "", AuthContext.userId(c), Instant.now()) == 0) {
            alreadyDecided(c);
            return;
        }
        c.json(200, GoJson.h("status", "rejected"));
    }

    /**
     * The optional reason. A body that is not JSON counts as none, and, as in Go's decoder, a value of another type
     * is passed over while a later spelling of the key still counts.
     */
    static String rejectReason(byte[] body) {
        String reason = "";
        try (JsonParser in = GoJson.MAPPER.createParser(body)) {
            if (in.nextToken() != JsonToken.START_OBJECT) {
                return "";
            }
            while (in.nextToken() == JsonToken.FIELD_NAME) {
                boolean named = in.currentName().equalsIgnoreCase("reason");
                if (in.nextToken() == JsonToken.VALUE_STRING && named) {
                    reason = in.getText();
                }
                in.skipChildren();
            }
            return reason;
        } catch (IOException e) {
            return "";
        }
    }

    /** The pending plan of the {@code :id} parameter; null once this answered instead. */
    private SetupPlanRow decidablePlan(Ctx c) {
        Handle tx = Db.tx(c);
        SetupPlanRow plan = setupPlanRepository.findById(tx, c.param("id")).orElse(null);
        if (plan == null) {
            c.json(404, GoJson.error("Proposal not found"));
            return null;
        }
        if (!projectController.requireOrgWrite(c, tx, plan.organizationId())) {
            return null;
        }
        if (!plan.status().equals("pending")) {
            alreadyDecided(c);
            return null;
        }
        return plan;
    }

    private static void alreadyDecided(Ctx c) {
        c.json(409, GoJson.error("This proposal was already decided"));
    }
}
