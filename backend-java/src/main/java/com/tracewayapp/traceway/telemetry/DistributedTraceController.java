package com.tracewayapp.traceway.telemetry;

import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.binding.Binder;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.projects.Project;
import com.tracewayapp.traceway.projects.ProjectRepository;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** {@code distributed_trace.controller.go}. */
final class DistributedTraceController {
    private DistributedTraceController() {}

    record DistributedTraceRequest(Instant recordedAt) {}

    record Response(String traceId, List<DistributedTrace.Node> nodes) {}

    static void get(Ctx c) {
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
        for (Project project : Db.transaction(tx -> ProjectRepository.get().findByUserId(tx, AuthContext.userId(c)))) {
            projects.put(project.id(), project.name());
        }
        c.json(200, new Response(traceId, projects.isEmpty() ? List.of()
                : DistributedTrace.read(traceId, projects, at == null || at.equals(Requests.ZERO_TIME) ? Instant.now() : at)));
    }
}
