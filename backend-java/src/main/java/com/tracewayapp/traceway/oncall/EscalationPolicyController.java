package com.tracewayapp.traceway.oncall;

import com.tracewayapp.traceway.alerting.AlertModels.NotificationChannel;
import com.tracewayapp.traceway.alerting.NotificationChannelRepository;
import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.HttpException;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.oncall.OncallModels.EscalationPolicy;
import com.tracewayapp.traceway.projects.Project;
import com.tracewayapp.traceway.projects.ProjectRepository;
import com.tracewayapp.traceway.util.GoFormat;
import com.tracewayapp.traceway.util.GoStrings;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Instant;
import java.util.List;
import org.jdbi.v3.core.Handle;

/** {@code escalation_policy.controller.go}. */
@Singleton
final class EscalationPolicyController {
    private final ProjectRepository projectRepository;
    private final EscalationPolicyRepository escalationPolicyRepository;
    private final NotificationChannelRepository notificationChannelRepository;
    private final Definitions definitions;

    @Inject
    EscalationPolicyController(ProjectRepository projectRepository, EscalationPolicyRepository escalationPolicyRepository,
            NotificationChannelRepository notificationChannelRepository, Definitions definitions) {
        this.projectRepository = projectRepository;
        this.escalationPolicyRepository = escalationPolicyRepository;
        this.notificationChannelRepository = notificationChannelRepository;
        this.definitions = definitions;
    }

    record Request(String name, RawJson definition) {}

    /** The policies of the project's organization, which any project member may pick from. */
    void listForProject(Ctx c) {
        Handle tx = Db.tx(c);
        Integer organizationId = projectRepository.findById(tx, AuthContext.projectId(c)).map(Project::organizationId)
                .orElse(null);
        c.json(200, GoJson.h("policies", organizationId == null ? List.of()
                : escalationPolicyRepository.findByOrganization(tx, organizationId)));
    }

    void listForOrganization(Ctx c) {
        c.json(200, GoJson.h("policies",
                escalationPolicyRepository.findByOrganization(Db.tx(c), AuthContext.organizationId(c))));
    }

    void create(Ctx c) {
        int organizationId = AuthContext.organizationId(c);
        Instant now = Instant.now();
        EscalationPolicy policy = bind(c, new EscalationPolicy(0, organizationId, "", null, AuthContext.userId(c), now, now));
        if (policy != null) {
            int id = escalationPolicyRepository.create(Db.tx(c), policy);
            c.json(201, new EscalationPolicy(id, organizationId, policy.name(), policy.definition(), policy.createdBy(), now, now));
        }
    }

    void update(Ctx c) {
        EscalationPolicy existing = load(c);
        EscalationPolicy policy = bind(c, existing);
        if (policy != null) {
            escalationPolicyRepository.update(Db.tx(c), policy);
            c.json(200, policy);
        }
    }

    /** The policy with the request's name and definition. */
    private EscalationPolicy bind(Ctx c, EscalationPolicy policy) {
        Request request = Bodies.bind(c, Request.class, "Invalid request body");
        Handle tx = Db.tx(c);
        String name = GoStrings.trimSpace(request.name);
        String problem = null;
        if (name.isEmpty()) {
            problem = "A policy name is required.";
        } else if (GoStrings.utf8Length(name) > 100) {
            problem = "The policy name can be at most 100 characters.";
        } else if (escalationPolicyRepository.findByName(tx, policy.organizationId(), name)
                .filter(p -> p.id() != policy.id()).isPresent()) {
            problem = "An escalation policy with this name already exists.";
        }
        if (problem == null) {
            try {
                RawJson definition = RawJson.of(definitions.validPolicy(tx, policy.organizationId(), request.definition));
                return new EscalationPolicy(policy.id(), policy.organizationId(), name, definition, policy.createdBy(),
                        policy.createdAt(), Instant.now());
            } catch (InvalidException e) {
                problem = e.getMessage();
            }
        }
        throw HttpException.invalid(problem);
    }

    /** Refused while an escalation channel uses the policy, so a rule cannot silently stop paging. */
    void delete(Ctx c) {
        EscalationPolicy policy = load(c);
        Handle tx = Db.tx(c);
        List<String> channels = notificationChannelRepository.findEscalationByOrganization(tx, policy.organizationId())
                .stream().filter(ch -> Pager.policyId(ch.config()) == policy.id()).map(NotificationChannel::name).toList();
        if (!channels.isEmpty()) {
            throw HttpException.invalid("This policy is used by notification channel(s): " + String.join(", ", channels)
                    + ". Remove those channels first.");
        }
        escalationPolicyRepository.delete(tx, policy.id());
        c.json(200, GoJson.h("message", "Escalation policy deleted"));
    }

    private EscalationPolicy load(Ctx c) {
        Integer id = GoFormat.atoi(c.param("id"));
        if (id == null) {
            throw HttpException.badRequest("Invalid policy ID");
        }
        EscalationPolicy policy = escalationPolicyRepository.findById(Db.tx(c), id)
                .filter(p -> p.organizationId() == AuthContext.organizationId(c)).orElse(null);
        if (policy == null) {
            throw HttpException.notFound("Escalation policy not found");
        }
        return policy;
    }
}
