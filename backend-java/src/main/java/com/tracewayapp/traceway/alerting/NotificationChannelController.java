package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.alerting.AlertModels.NotificationChannel;
import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.oncall.EscalationPolicyRepository;
import com.tracewayapp.traceway.oncall.Pager;
import com.tracewayapp.traceway.projects.Project;
import com.tracewayapp.traceway.projects.ProjectRepository;
import com.tracewayapp.traceway.util.GoFormat;
import com.tracewayapp.traceway.util.GoStrings;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import org.jdbi.v3.core.Handle;

/** {@code notification_channel.controller.go}. */
final class NotificationChannelController {
    private NotificationChannelController() {}

    private static final Set<String> TYPES =
            Set.of("email", "webhook", "slack", "github", "pushover", "telegram", Dispatch.ESCALATION);

    record Request(String name, Boolean enabled, String channelType, RawJson config) {}

    static void list(Ctx c) {
        c.json(200, GoJson.h("channels", NotificationChannelRepository.get().findByProject(Db.tx(c), AuthContext.projectId(c))));
    }

    static void create(Ctx c) {
        Request request = bind(c);
        if (request == null) {
            return;
        }
        int userId = AuthContext.userId(c);
        Instant now = Instant.now();
        NotificationChannel channel = new NotificationChannel(0, AuthContext.projectId(c), request.name, request.channelType,
                request.config, request.enabled == null || request.enabled, userId > 0 ? userId : null, now, now);
        int id = NotificationChannelRepository.get().create(Db.tx(c), channel);
        c.json(201, new NotificationChannel(id, channel.projectId(), channel.name(), channel.channelType(), channel.config(),
                channel.enabled(), channel.createdBy(), now, now));
    }

    static void update(Ctx c) {
        Integer id = id(c);
        Request request = id == null ? null : bind(c);
        if (request == null) {
            return;
        }
        Handle tx = Db.tx(c);
        NotificationChannel existing = find(tx, id, AuthContext.projectId(c));
        if (existing == null) {
            c.json(404, GoJson.error("channel not found"));
            return;
        }
        NotificationChannel channel = new NotificationChannel(existing.id(), existing.projectId(), request.name,
                request.channelType, request.config, request.enabled == null ? existing.enabled() : request.enabled,
                existing.createdBy(), existing.createdAt(), Instant.now());
        NotificationChannelRepository.get().update(tx, channel);
        c.json(200, channel);
    }

    static void delete(Ctx c) {
        Integer id = id(c);
        if (id == null) {
            return;
        }
        Handle tx = Db.tx(c);
        if (find(tx, id, AuthContext.projectId(c)) != null) {
            NotificationChannelRepository.get().delete(tx, id);
        }
        c.json(200, GoJson.h("deleted", true));
    }

    /** Sends a test message now. An escalation channel opens a real page, so the whole loop is exercised. */
    static void test(Ctx c) throws Exception {
        Integer id = id(c);
        if (id == null) {
            return;
        }
        UUID projectId = AuthContext.projectId(c);
        NotificationChannel channel = Db.transaction(tx -> find(tx, id, projectId));
        if (channel == null) {
            c.json(404, GoJson.error("channel not found"));
            return;
        }
        String error;
        if (channel.channelType().equals(Dispatch.ESCALATION)) {
            int policyId = Pager.policyId(channel.config());
            if (policyId == 0) {
                error = "An escalation policy is required.";
            } else {
                error = Pager.openTestPage(policyId, projectId, id, channel.name()) ? null
                        : "A test page for this channel is still open. Resolve it before testing again.";
            }
        } else {
            error = Adapter.test(channel.channelType(), channel.config(), Messages.testChannel());
        }
        if (error == null) {
            c.json(200, GoJson.h("success", true));
        } else {
            c.json(422, GoJson.error(error));
        }
    }

    private static Integer id(Ctx c) {
        Integer id = GoFormat.atoi(c.param("id"));
        if (id == null) {
            c.json(400, GoJson.error("Invalid channel id"));
        }
        return id;
    }

    static NotificationChannel find(Handle tx, int id, UUID projectId) {
        return NotificationChannelRepository.get().findById(tx, id).filter(ch -> ch.projectId().equals(projectId)).orElse(null);
    }

    /** The valid request, or null when it was answered. */
    private static Request bind(Ctx c) {
        Request r = Bodies.bind(c, Request.class, "Invalid request body");
        if (r == null) {
            return null;
        }
        String name = GoStrings.trimSpace(r.name);
        String problem = nameProblem(name);
        if (problem == null && !TYPES.contains(r.channelType)) {
            problem = "Channel type must be one of: email, webhook, slack, github, pushover, telegram, escalation.";
        }
        if (problem == null) {
            problem = r.channelType.equals(Dispatch.ESCALATION) ? policyProblem(Db.tx(c), AuthContext.projectId(c), r.config)
                    : Adapter.problem(r.channelType, r.config);
        }
        if (problem != null) {
            c.json(422, GoJson.error(problem));
            return null;
        }
        return new Request(name, r.enabled, r.channelType, r.config);
    }

    static String nameProblem(String name) {
        if (name.isEmpty()) {
            return "Name is required.";
        }
        return GoStrings.utf8Length(name) > 200 ? "Name must be 200 characters or fewer." : null;
    }

    private static String policyProblem(Handle tx, UUID projectId, RawJson config) {
        int policyId = Pager.policyId(config);
        if (policyId == 0) {
            return "An escalation policy is required.";
        }
        Integer organizationId = ProjectRepository.get().findById(tx, projectId).map(Project::organizationId).orElse(null);
        boolean found = organizationId != null && EscalationPolicyRepository.get().findById(tx, policyId)
                .filter(p -> p.organizationId() == organizationId).isPresent();
        return found ? null : "Escalation policy not found in this project's organization.";
    }
}
