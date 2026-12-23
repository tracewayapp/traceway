package com.tracewayapp.traceway.auth;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * {@code middleware/agent_routes.go}: every route reachable with an agent credential (personal access tokens and
 * CLI/MCP OAuth tokens), keyed {@code METHOD /api/path} by the route pattern. Anything missing is denied, so a new
 * dashboard route is never exposed to agents by accident. Generated from the Go map: keep the two in step.
 */
public final class AgentRoutes {
    private AgentRoutes() {}

    public enum Access { READ, WRITE }

    private static final Map<String, Access> ROUTES = build();

    private static Map<String, Access> build() {
        Map<String, Access> m = new HashMap<>();
        m.put("GET /api/organizations/:organizationId/members", Access.READ);
        m.put("GET /api/notification-channels", Access.READ);
        m.put("POST /api/notification-channels", Access.WRITE);
        m.put("PUT /api/notification-channels/:id", Access.WRITE);
        m.put("DELETE /api/notification-channels/:id", Access.WRITE);
        m.put("POST /api/notification-channels/:id/test", Access.WRITE);
        m.put("POST /api/notification-rules", Access.WRITE);
        m.put("PUT /api/notification-rules/:id", Access.WRITE);
        m.put("DELETE /api/notification-rules/:id", Access.WRITE);
        m.put("POST /api/organizations/:organizationId/teams", Access.WRITE);
        m.put("PUT /api/organizations/:organizationId/teams/:teamId", Access.WRITE);
        m.put("DELETE /api/organizations/:organizationId/teams/:teamId", Access.WRITE);
        m.put("PUT /api/organizations/:organizationId/teams/:teamId/members", Access.WRITE);
        m.put("PUT /api/organizations/:organizationId/teams/:teamId/projects", Access.WRITE);
        m.put("POST /api/organizations/:organizationId/schedules", Access.WRITE);
        m.put("PUT /api/organizations/:organizationId/schedules/:scheduleId", Access.WRITE);
        m.put("DELETE /api/organizations/:organizationId/schedules/:scheduleId", Access.WRITE);
        m.put("POST /api/organizations/:organizationId/schedules/:scheduleId/overrides", Access.WRITE);
        m.put("DELETE /api/organizations/:organizationId/schedules/:scheduleId/overrides/:overrideId", Access.WRITE);
        m.put("POST /api/organizations/:organizationId/escalation-policies", Access.WRITE);
        m.put("PUT /api/organizations/:organizationId/escalation-policies/:id", Access.WRITE);
        m.put("DELETE /api/organizations/:organizationId/escalation-policies/:id", Access.WRITE);
        m.put("GET /api/contact-methods", Access.READ);
        m.put("POST /api/contact-methods", Access.WRITE);
        m.put("PUT /api/contact-methods/:id", Access.WRITE);
        m.put("DELETE /api/contact-methods/:id", Access.WRITE);
        m.put("POST /api/contact-methods/:id/test", Access.WRITE);
        m.put("POST /api/contact-methods/:id/verify", Access.WRITE);
        m.put("POST /api/contact-methods/:id/resend-code", Access.WRITE);
        m.put("GET /api/user-notification-rules", Access.READ);
        m.put("PUT /api/user-notification-rules", Access.WRITE);
        m.put("GET /api/projects", Access.READ);
        m.put("GET /api/sdk-config/rules", Access.READ);
        m.put("POST /api/sdk-config/preview", Access.READ);
        m.put("POST /api/sdk-config/rules", Access.WRITE);
        m.put("PUT /api/sdk-config/rules/:id", Access.WRITE);
        m.put("PUT /api/sdk-config/rules/reorder", Access.WRITE);
        m.put("DELETE /api/sdk-config/rules/:id", Access.WRITE);
        m.put("GET /api/dashboard", Access.READ);
        m.put("GET /api/dashboard/overview", Access.READ);
        m.put("GET /api/metrics/application", Access.READ);
        m.put("GET /api/metrics/stats", Access.READ);
        m.put("GET /api/metrics/server", Access.READ);
        m.put("POST /api/metrics/query", Access.READ);
        m.put("GET /api/metrics/discover", Access.READ);
        m.put("GET /api/metrics/discover/tags", Access.READ);
        m.put("GET /api/metrics/discover/instances", Access.READ);
        m.put("GET /api/metrics/discover/org", Access.READ);
        m.put("GET /api/prometheus/:projectId/api/v1/query", Access.READ);
        m.put("POST /api/prometheus/:projectId/api/v1/query", Access.READ);
        m.put("GET /api/prometheus/:projectId/api/v1/query_range", Access.READ);
        m.put("POST /api/prometheus/:projectId/api/v1/query_range", Access.READ);
        m.put("GET /api/prometheus/:projectId/api/v1/series", Access.READ);
        m.put("POST /api/prometheus/:projectId/api/v1/series", Access.READ);
        m.put("GET /api/prometheus/:projectId/api/v1/labels", Access.READ);
        m.put("POST /api/prometheus/:projectId/api/v1/labels", Access.READ);
        m.put("GET /api/prometheus/:projectId/api/v1/label/:name/values", Access.READ);
        m.put("GET /api/prometheus/:projectId/api/v1/metadata", Access.READ);
        m.put("GET /api/prometheus/:projectId/api/v1/status/buildinfo", Access.READ);
        m.put("GET /api/prometheus/:projectId/api/v1/query_exemplars", Access.READ);
        m.put("POST /api/prometheus/:projectId/api/v1/query_exemplars", Access.READ);
        m.put("GET /api/prometheus/:projectId/api/v1/format_query", Access.READ);
        m.put("POST /api/prometheus/:projectId/api/v1/format_query", Access.READ);
        m.put("GET /api/loki/:projectId/loki/api/v1/query", Access.READ);
        m.put("POST /api/loki/:projectId/loki/api/v1/query", Access.READ);
        m.put("GET /api/loki/:projectId/loki/api/v1/query_range", Access.READ);
        m.put("POST /api/loki/:projectId/loki/api/v1/query_range", Access.READ);
        m.put("GET /api/loki/:projectId/loki/api/v1/series", Access.READ);
        m.put("POST /api/loki/:projectId/loki/api/v1/series", Access.READ);
        m.put("GET /api/loki/:projectId/loki/api/v1/labels", Access.READ);
        m.put("POST /api/loki/:projectId/loki/api/v1/labels", Access.READ);
        m.put("GET /api/loki/:projectId/loki/api/v1/index/stats", Access.READ);
        m.put("POST /api/loki/:projectId/loki/api/v1/index/stats", Access.READ);
        m.put("GET /api/loki/:projectId/loki/api/v1/label", Access.READ);
        m.put("GET /api/loki/:projectId/loki/api/v1/label/:name/values", Access.READ);
        m.put("GET /api/loki/:projectId/loki/api/v1/detected_fields", Access.READ);
        m.put("GET /api/loki/:projectId/loki/api/v1/detected_labels", Access.READ);
        m.put("GET /api/loki/:projectId/loki/api/v1/patterns", Access.READ);
        m.put("GET /api/loki/:projectId/loki/api/v1/index/volume", Access.READ);
        m.put("GET /api/loki/:projectId/loki/api/v1/index/volume_range", Access.READ);
        m.put("GET /api/loki/:projectId/loki/api/v1/status/buildinfo", Access.READ);
        m.put("POST /api/dashboards/:id/embed-token", Access.READ);
        m.put("POST /api/dashboards/import", Access.WRITE);
        m.put("GET /api/dashboards", Access.READ);
        m.put("GET /api/dashboards/library", Access.READ);
        m.put("GET /api/dashboards/starred", Access.READ);
        m.put("GET /api/dashboards/:id", Access.READ);
        m.put("GET /api/dashboards/:id/export", Access.READ);
        m.put("GET /api/dashboard-templates", Access.READ);
        m.put("POST /api/personal-access-tokens", Access.WRITE);
        m.put("GET /api/personal-access-tokens", Access.READ);
        m.put("POST /api/endpoints", Access.READ);
        m.put("POST /api/endpoints/grouped", Access.READ);
        m.put("POST /api/endpoints/endpoint", Access.READ);
        m.put("POST /api/endpoints/chart", Access.READ);
        m.put("GET /api/endpoints/slow", Access.READ);
        m.put("POST /api/endpoints/:endpointId", Access.READ);
        m.put("POST /api/endpoints/slow", Access.WRITE);
        m.put("POST /api/tasks", Access.READ);
        m.put("POST /api/tasks/grouped", Access.READ);
        m.put("POST /api/tasks/task", Access.READ);
        m.put("POST /api/tasks/:taskId", Access.READ);
        m.put("POST /api/sessions", Access.READ);
        m.put("POST /api/sessions/:sessionId", Access.READ);
        m.put("POST /api/profiles/grouped", Access.READ);
        m.put("POST /api/profiles/series", Access.READ);
        m.put("POST /api/profiles/series/breakdown", Access.READ);
        m.put("POST /api/profiles/dimensions", Access.READ);
        m.put("POST /api/profiles/types", Access.READ);
        m.put("POST /api/profiles/flamegraph", Access.READ);
        m.put("POST /api/profiles/top", Access.READ);
        m.put("POST /api/profiles/labels", Access.READ);
        m.put("POST /api/ai-traces/grouped", Access.READ);
        m.put("POST /api/ai-traces/trace", Access.READ);
        m.put("POST /api/ai-traces/:traceId", Access.READ);
        m.put("POST /api/ai-conversations/grouped", Access.READ);
        m.put("POST /api/ai-conversations/conversation", Access.READ);
        m.put("POST /api/ai-users/grouped", Access.READ);
        m.put("POST /api/distributed-traces/:traceId", Access.READ);
        m.put("GET /api/otel/spans/:traceId/:spanId", Access.READ);
        m.put("POST /api/spans/search", Access.READ);
        m.put("GET /api/spans/traces/:traceId", Access.READ);
        m.put("GET /api/spans/traces/:traceId/spans/:spanId/attributes", Access.READ);
        m.put("POST /api/logs", Access.READ);
        m.put("POST /api/exception-stack-traces", Access.READ);
        m.put("POST /api/exception-stack-traces/by-id/:exceptionId", Access.READ);
        m.put("POST /api/exception-stack-traces/:hash", Access.READ);
        m.put("POST /api/exception-stack-traces/archive", Access.WRITE);
        m.put("POST /api/exception-stack-traces/unarchive", Access.WRITE);
        m.put("GET /api/notification-rules", Access.READ);
        m.put("POST /api/notification-history", Access.READ);
        m.put("POST /api/notification-rules/:id/toggle", Access.WRITE);
        m.put("POST /api/notification-rules/:id/snooze", Access.WRITE);
        m.put("GET /api/synthetics/checks", Access.READ);
        m.put("POST /api/synthetics/overview", Access.READ);
        m.put("GET /api/synthetics/checks/:id", Access.READ);
        m.put("POST /api/synthetics/checks/:id/results", Access.READ);
        m.put("POST /api/synthetics/checks/:id/series", Access.READ);
        m.put("GET /api/synthetics/open-count", Access.READ);
        m.put("GET /api/slos", Access.READ);
        m.put("GET /api/slos/:id", Access.READ);
        m.put("POST /api/slos/:id/series", Access.READ);
        m.put("GET /api/slos/breached-count", Access.READ);
        m.put("POST /api/slos/preview", Access.READ);
        m.put("POST /api/slos", Access.WRITE);
        m.put("PUT /api/slos/:id", Access.WRITE);
        m.put("DELETE /api/slos/:id", Access.WRITE);
        m.put("POST /api/synthetics/checks", Access.WRITE);
        m.put("PUT /api/synthetics/checks/:id", Access.WRITE);
        m.put("DELETE /api/synthetics/checks/:id", Access.WRITE);
        m.put("POST /api/synthetics/checks/:id/run", Access.WRITE);
        m.put("GET /api/organizations/:organizationId/overview/servers", Access.READ);
        m.put("POST /api/organizations/:organizationId/overview/issues", Access.READ);
        m.put("POST /api/organizations/:organizationId/overview/pages", Access.READ);
        m.put("GET /api/organizations/:organizationId/overview/counts", Access.READ);
        m.put("POST /api/organizations/:organizationId/overview/incidents", Access.READ);
        m.put("GET /api/organizations/:organizationId/overview/monitors", Access.READ);
        m.put("GET /api/organizations/:organizationId/status-pages", Access.READ);
        m.put("POST /api/organizations/:organizationId/status-pages", Access.WRITE);
        m.put("PUT /api/organizations/:organizationId/status-pages/:id", Access.WRITE);
        m.put("DELETE /api/organizations/:organizationId/status-pages/:id", Access.WRITE);
        m.put("GET /api/organizations/:organizationId/incidents", Access.READ);
        m.put("GET /api/organizations/:organizationId/incidents/:incidentId/updates", Access.READ);
        m.put("GET /api/organizations/:organizationId/status-pages/:id/incidents", Access.READ);
        m.put("GET /api/post-mortems", Access.READ);
        m.put("GET /api/post-mortems/:id", Access.READ);
        m.put("GET /api/post-mortems/:id/activity", Access.READ);
        m.put("POST /api/post-mortems", Access.WRITE);
        m.put("PUT /api/post-mortems/:id", Access.WRITE);
        m.put("GET /api/organizations/:organizationId/teams", Access.READ);
        m.put("GET /api/organizations/:organizationId/schedules", Access.READ);
        m.put("GET /api/organizations/:organizationId/schedules/:scheduleId", Access.READ);
        m.put("GET /api/organizations/:organizationId/schedules/:scheduleId/timeline", Access.READ);
        m.put("GET /api/organizations/:organizationId/oncall/now", Access.READ);
        m.put("GET /api/oncall/current", Access.READ);
        m.put("GET /api/escalation-policies", Access.READ);
        m.put("GET /api/organizations/:organizationId/escalation-policies", Access.READ);
        m.put("POST /api/pages", Access.READ);
        m.put("POST /api/pages/for-issues", Access.READ);
        m.put("GET /api/pages/open-count", Access.READ);
        m.put("GET /api/pages/:id", Access.READ);
        m.put("POST /api/pages/:id/acknowledge", Access.WRITE);
        m.put("POST /api/pages/:id/resolve", Access.WRITE);
        return m;
    }

    private static final Map<String, Access> EXTENSIONS = Collections.synchronizedMap(new HashMap<>());

    /** {@code agentRouteAccess}: null when the route is not open to agents. */
    public static Access access(String method, String fullPath) {
        String key = method + " " + fullPath;
        Access a = ROUTES.get(key);
        return a != null ? a : EXTENSIONS.get(key);
    }

    /** {@code AllowAgentRoute}: an extension adds a route; a write must name {@code :organizationId} or be project-scoped. */
    public static void allow(String method, String fullPath, boolean write) {
        if (!fullPath.startsWith("/api/")) {
            throw new IllegalArgumentException("AllowAgentRoute: \"" + fullPath + "\" is not an /api/ route");
        }
        String key = method + " " + fullPath;
        if (access(method, fullPath) != null) {
            throw new IllegalArgumentException("AllowAgentRoute: " + key + " is already in the agent allowlist");
        }
        if (!write && !method.equals("GET") && !method.equals("HEAD")) {
            throw new IllegalArgumentException("AllowAgentRoute: " + key + " can only be added as a write");
        }
        EXTENSIONS.put(key, write ? Access.WRITE : Access.READ);
    }

    public static Set<String> keys() {
        java.util.Set<String> all = new java.util.TreeSet<>(ROUTES.keySet());
        all.addAll(EXTENSIONS.keySet());
        return all;
    }
}
