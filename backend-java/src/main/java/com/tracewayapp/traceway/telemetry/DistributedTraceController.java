package com.tracewayapp.traceway.telemetry;

import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.binding.Binder;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.projects.Project;
import com.tracewayapp.traceway.projects.ProjectRepository;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** {@code distributed_trace.controller.go}. */
@Singleton
final class DistributedTraceController {
    private final Db db;
    private final ProjectRepository projectRepository;
    private final DistributedTrace distributedTrace;

    @Inject
    DistributedTraceController(Db db, ProjectRepository projectRepository, DistributedTrace distributedTrace) {
        this.db = db;
        this.projectRepository = projectRepository;
        this.distributedTrace = distributedTrace;
    }

    record DistributedTraceRequest(Instant recordedAt) {}

    record Response(String traceId, List<DistributedTrace.Node> nodes) {}

    void get(Ctx c) {
        String traceId = OtelIds.normalize(c.param("traceId"));
        if (!OtelIds.isTrace(traceId)) {
            c.json(400, GoJson.error("Invalid traceId"));
            return;
        }
        Instant at = null;
        try {
            at = c.bindJson(DistributedTraceRequest.class).recordedAt;
        } catch (Binder.BindException e) {
            if (!e.getMessage().equals("EOF")) {
                Bodies.rejectBindError(c, e, "Invalid distributed trace request");
                return;
            }
        }
        Map<UUID, String> projects = new LinkedHashMap<>();
        for (Project project : db.transaction(tx -> projectRepository.findByUserId(tx, AuthContext.userId(c)))) {
            projects.put(project.id(), project.name());
        }
        c.json(200, new Response(traceId, projects.isEmpty() ? List.of()
                : distributedTrace.read(traceId, projects, at == null || at.equals(Requests.ZERO_TIME) ? Instant.now() : at)));
    }
}
