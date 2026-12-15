package middleware

import (
	"fmt"
	"net/http"
	"strings"
	"sync"
)

type agentAccess int

const (
	agentRead agentAccess = iota + 1
	agentWrite
)

// agentRoutes is the complete surface reachable with an agent credential
// (personal access tokens and CLI/MCP OAuth tokens). Anything missing is
// denied, so a new dashboard route is never exposed to agents by accident.
// Writes use projectId to resolve the organization opt-in and audit scope.
// Organization routes must also match that project's organization.
var agentRoutes = map[string]agentAccess{
	"GET /api/organizations/:organizationId/members":                                        agentRead,
	"GET /api/notification-channels":                                                        agentRead,
	"POST /api/notification-channels":                                                       agentWrite,
	"PUT /api/notification-channels/:id":                                                    agentWrite,
	"DELETE /api/notification-channels/:id":                                                 agentWrite,
	"POST /api/notification-channels/:id/test":                                              agentWrite,
	"POST /api/notification-rules":                                                          agentWrite,
	"PUT /api/notification-rules/:id":                                                       agentWrite,
	"DELETE /api/notification-rules/:id":                                                    agentWrite,
	"POST /api/organizations/:organizationId/teams":                                         agentWrite,
	"PUT /api/organizations/:organizationId/teams/:teamId":                                  agentWrite,
	"DELETE /api/organizations/:organizationId/teams/:teamId":                               agentWrite,
	"PUT /api/organizations/:organizationId/teams/:teamId/members":                          agentWrite,
	"PUT /api/organizations/:organizationId/teams/:teamId/projects":                         agentWrite,
	"POST /api/organizations/:organizationId/schedules":                                     agentWrite,
	"PUT /api/organizations/:organizationId/schedules/:scheduleId":                          agentWrite,
	"DELETE /api/organizations/:organizationId/schedules/:scheduleId":                       agentWrite,
	"POST /api/organizations/:organizationId/schedules/:scheduleId/overrides":               agentWrite,
	"DELETE /api/organizations/:organizationId/schedules/:scheduleId/overrides/:overrideId": agentWrite,
	"POST /api/organizations/:organizationId/escalation-policies":                           agentWrite,
	"PUT /api/organizations/:organizationId/escalation-policies/:id":                        agentWrite,
	"DELETE /api/organizations/:organizationId/escalation-policies/:id":                     agentWrite,
	"GET /api/contact-methods":                                                              agentRead,
	"POST /api/contact-methods":                                                             agentWrite,
	"PUT /api/contact-methods/:id":                                                          agentWrite,
	"DELETE /api/contact-methods/:id":                                                       agentWrite,
	"POST /api/contact-methods/:id/test":                                                    agentWrite,
	"POST /api/contact-methods/:id/verify":                                                  agentWrite,
	"POST /api/contact-methods/:id/resend-code":                                             agentWrite,
	"GET /api/user-notification-rules":                                                      agentRead,
	"PUT /api/user-notification-rules":                                                      agentWrite,

	"GET /api/projects": agentRead,

	"GET /api/sdk-config/rules":         agentRead,
	"POST /api/sdk-config/preview":      agentRead,
	"POST /api/sdk-config/rules":        agentWrite,
	"PUT /api/sdk-config/rules/:id":     agentWrite,
	"PUT /api/sdk-config/rules/reorder": agentWrite,
	"DELETE /api/sdk-config/rules/:id":  agentWrite,

	"GET /api/dashboard":                  agentRead,
	"GET /api/dashboard/overview":         agentRead,
	"GET /api/metrics/application":        agentRead,
	"GET /api/metrics/stats":              agentRead,
	"GET /api/metrics/server":             agentRead,
	"POST /api/metrics/query":             agentRead,
	"GET /api/metrics/discover":           agentRead,
	"GET /api/metrics/discover/tags":      agentRead,
	"GET /api/metrics/discover/instances": agentRead,
	"GET /api/metrics/discover/org":       agentRead,

	"GET /api/prometheus/:projectId/api/v1/query":              agentRead,
	"POST /api/prometheus/:projectId/api/v1/query":             agentRead,
	"GET /api/prometheus/:projectId/api/v1/query_range":        agentRead,
	"POST /api/prometheus/:projectId/api/v1/query_range":       agentRead,
	"GET /api/prometheus/:projectId/api/v1/series":             agentRead,
	"POST /api/prometheus/:projectId/api/v1/series":            agentRead,
	"GET /api/prometheus/:projectId/api/v1/labels":             agentRead,
	"POST /api/prometheus/:projectId/api/v1/labels":            agentRead,
	"GET /api/prometheus/:projectId/api/v1/label/:name/values": agentRead,
	"GET /api/prometheus/:projectId/api/v1/metadata":           agentRead,
	"GET /api/prometheus/:projectId/api/v1/status/buildinfo":   agentRead,
	"GET /api/prometheus/:projectId/api/v1/query_exemplars":    agentRead,
	"POST /api/prometheus/:projectId/api/v1/query_exemplars":   agentRead,
	"GET /api/prometheus/:projectId/api/v1/format_query":       agentRead,
	"POST /api/prometheus/:projectId/api/v1/format_query":      agentRead,
	"GET /api/loki/:projectId/loki/api/v1/query":               agentRead,
	"POST /api/loki/:projectId/loki/api/v1/query":              agentRead,
	"GET /api/loki/:projectId/loki/api/v1/query_range":         agentRead,
	"POST /api/loki/:projectId/loki/api/v1/query_range":        agentRead,
	"GET /api/loki/:projectId/loki/api/v1/series":              agentRead,
	"POST /api/loki/:projectId/loki/api/v1/series":             agentRead,
	"GET /api/loki/:projectId/loki/api/v1/labels":              agentRead,
	"POST /api/loki/:projectId/loki/api/v1/labels":             agentRead,
	"GET /api/loki/:projectId/loki/api/v1/index/stats":         agentRead,
	"POST /api/loki/:projectId/loki/api/v1/index/stats":        agentRead,
	"GET /api/loki/:projectId/loki/api/v1/label":               agentRead,
	"GET /api/loki/:projectId/loki/api/v1/label/:name/values":  agentRead,
	"GET /api/loki/:projectId/loki/api/v1/detected_fields":     agentRead,
	"GET /api/loki/:projectId/loki/api/v1/detected_labels":     agentRead,
	"GET /api/loki/:projectId/loki/api/v1/patterns":            agentRead,
	"GET /api/loki/:projectId/loki/api/v1/index/volume":        agentRead,
	"GET /api/loki/:projectId/loki/api/v1/index/volume_range":  agentRead,
	"GET /api/loki/:projectId/loki/api/v1/status/buildinfo":    agentRead,
	"GET /api/tempo/:projectId/api/echo":                       agentRead,
	"GET /api/tempo/:projectId/api/status/buildinfo":           agentRead,
	"GET /api/tempo/:projectId/api/search":                     agentRead,
	"GET /api/tempo/:projectId/api/search/tags":                agentRead,
	"GET /api/tempo/:projectId/api/v2/search/tags":             agentRead,
	"GET /api/tempo/:projectId/api/search/tag/:name/values":    agentRead,
	"GET /api/tempo/:projectId/api/v2/search/tag/:name/values": agentRead,
	"GET /api/tempo/:projectId/api/traces/:traceId":            agentRead,
	"GET /api/tempo/:projectId/api/v2/traces/:traceId":         agentRead,
	"GET /api/tempo/:projectId/api/metrics/query_range":        agentRead,
	"GET /api/tempo/:projectId/api/metrics/query":              agentRead,
	"POST /tempopb.StreamingQuerier/Search":                    agentRead,
	"POST /tempopb.StreamingQuerier/MetricsQueryRange":         agentRead,
	"POST /tempopb.StreamingQuerier/MetricsQueryInstant":       agentRead,

	"POST /api/dashboards/:id/embed-token": agentRead,
	"POST /api/dashboards/import":          agentWrite,
	"GET /api/dashboards":                  agentRead,
	"GET /api/dashboards/library":          agentRead,
	"GET /api/dashboards/starred":          agentRead,
	"GET /api/dashboards/:id":              agentRead,
	"GET /api/dashboards/:id/export":       agentRead,
	"GET /api/dashboard-templates":         agentRead,

	// Agents mint read tokens only (patController.Create), so a write credential
	// can never outlive its own 90 days through a fresh write token.
	"POST /api/personal-access-tokens": agentWrite,
	"GET /api/personal-access-tokens":  agentRead,

	"POST /api/endpoints":             agentRead,
	"POST /api/endpoints/grouped":     agentRead,
	"POST /api/endpoints/endpoint":    agentRead,
	"POST /api/endpoints/chart":       agentRead,
	"GET /api/endpoints/slow":         agentRead,
	"POST /api/endpoints/:endpointId": agentRead,
	"POST /api/endpoints/slow":        agentWrite,

	"POST /api/tasks":         agentRead,
	"POST /api/tasks/grouped": agentRead,
	"POST /api/tasks/task":    agentRead,
	"POST /api/tasks/:taskId": agentRead,

	"POST /api/sessions":            agentRead,
	"POST /api/sessions/:sessionId": agentRead,

	"POST /api/profiles/grouped":          agentRead,
	"POST /api/profiles/series":           agentRead,
	"POST /api/profiles/series/breakdown": agentRead,
	"POST /api/profiles/dimensions":       agentRead,
	"POST /api/profiles/types":            agentRead,
	"POST /api/profiles/flamegraph":       agentRead,
	"POST /api/profiles/top":              agentRead,
	"POST /api/profiles/labels":           agentRead,

	"POST /api/ai-traces/grouped":             agentRead,
	"POST /api/ai-traces/trace":               agentRead,
	"POST /api/ai-traces/:traceId":            agentRead,
	"POST /api/ai-conversations/grouped":      agentRead,
	"POST /api/ai-conversations/conversation": agentRead,
	"POST /api/ai-users/grouped":              agentRead,

	"POST /api/distributed-traces/:traceId":                   agentRead,
	"GET /api/otel/spans/:traceId/:spanId":                    agentRead,
	"POST /api/spans/search":                                  agentRead,
	"GET /api/spans/traces/:traceId":                          agentRead,
	"GET /api/spans/traces/:traceId/spans/:spanId/attributes": agentRead,

	"POST /api/logs": agentRead,

	"POST /api/exception-stack-traces":                    agentRead,
	"POST /api/exception-stack-traces/by-id/:exceptionId": agentRead,
	"POST /api/exception-stack-traces/:hash":              agentRead,
	"POST /api/exception-stack-traces/archive":            agentWrite,
	"POST /api/exception-stack-traces/unarchive":          agentWrite,

	"GET /api/notification-rules":             agentRead,
	"POST /api/notification-history":          agentRead,
	"POST /api/notification-rules/:id/toggle": agentWrite,
	"POST /api/notification-rules/:id/snooze": agentWrite,

	"GET /api/synthetics/checks":              agentRead,
	"POST /api/synthetics/overview":           agentRead,
	"GET /api/synthetics/checks/:id":          agentRead,
	"POST /api/synthetics/checks/:id/results": agentRead,
	"POST /api/synthetics/checks/:id/series":  agentRead,
	"GET /api/synthetics/open-count":          agentRead,
	"GET /api/slos":                           agentRead,
	"GET /api/slos/:id":                       agentRead,
	"POST /api/slos/:id/series":               agentRead,
	"GET /api/slos/breached-count":            agentRead,
	"POST /api/slos/preview":                  agentRead,
	"POST /api/slos":                          agentWrite,
	"PUT /api/slos/:id":                       agentWrite,
	"DELETE /api/slos/:id":                    agentWrite,
	"POST /api/synthetics/checks":             agentWrite,
	"PUT /api/synthetics/checks/:id":          agentWrite,
	"DELETE /api/synthetics/checks/:id":       agentWrite,
	"POST /api/synthetics/checks/:id/run":     agentWrite,

	"GET /api/organizations/:organizationId/overview/servers":    agentRead,
	"POST /api/organizations/:organizationId/overview/issues":    agentRead,
	"POST /api/organizations/:organizationId/overview/pages":     agentRead,
	"GET /api/organizations/:organizationId/overview/counts":     agentRead,
	"POST /api/organizations/:organizationId/overview/incidents": agentRead,
	"GET /api/organizations/:organizationId/overview/monitors":   agentRead,

	"GET /api/organizations/:organizationId/status-pages":                  agentRead,
	"POST /api/organizations/:organizationId/status-pages":                 agentWrite,
	"PUT /api/organizations/:organizationId/status-pages/:id":              agentWrite,
	"DELETE /api/organizations/:organizationId/status-pages/:id":           agentWrite,
	"GET /api/organizations/:organizationId/incidents":                     agentRead,
	"GET /api/organizations/:organizationId/incidents/:incidentId/updates": agentRead,
	"GET /api/organizations/:organizationId/status-pages/:id/incidents":    agentRead,

	"GET /api/post-mortems":              agentRead,
	"GET /api/post-mortems/:id":          agentRead,
	"GET /api/post-mortems/:id/activity": agentRead,
	"POST /api/post-mortems":             agentWrite,
	"PUT /api/post-mortems/:id":          agentWrite,

	"GET /api/organizations/:organizationId/teams":                          agentRead,
	"GET /api/organizations/:organizationId/schedules":                      agentRead,
	"GET /api/organizations/:organizationId/schedules/:scheduleId":          agentRead,
	"GET /api/organizations/:organizationId/schedules/:scheduleId/timeline": agentRead,
	"GET /api/organizations/:organizationId/oncall/now":                     agentRead,
	"GET /api/oncall/current":                                               agentRead,
	"GET /api/escalation-policies":                                          agentRead,
	"GET /api/organizations/:organizationId/escalation-policies":            agentRead,

	"POST /api/pages":                 agentRead,
	"POST /api/pages/for-issues":      agentRead,
	"GET /api/pages/open-count":       agentRead,
	"GET /api/pages/:id":              agentRead,
	"POST /api/pages/:id/acknowledge": agentWrite,
	"POST /api/pages/:id/resolve":     agentWrite,
}

// agentRoutesMu lets AllowAgentRoute add a route while requests read the
// allowlist, should a module register one after the server started.
var agentRoutesMu sync.RWMutex

// AllowAgentRoute adds a route to the allowlist, for a module that registers
// its own API routes (Traceway Cloud's AI SRE). A write route gets the checks
// of the built-in ones (authorizeAgentRequest): the write scope, a projectId
// query parameter naming a project the caller can access, that project's
// organization's Agent Access, and, when the path has a parameter named
// organizationId, that it is the project's organization. The comparison
// reads only that name, so an organization in a write path must be
// :organizationId; another name would let a project of one organization
// authorize a write to another.
//
// It panics on a route already listed, built in or added before, so an
// extension can never turn a built-in write into a read; on a read that is
// not GET or HEAD, since an extension's mutating route must pass the write
// checks; and on a method or path that could never match a request.
// namesOrganizationID reports whether every organization parameter in a
// route is exactly :organizationId; :organizationIdOther would slip past a
// prefix check, and the gate never sees it.
func namesOrganizationID(fullPath string) bool {
	segments := strings.Split(fullPath, "/")
	for i := 0; i+1 < len(segments); i++ {
		if segments[i] == "organizations" && strings.HasPrefix(segments[i+1], ":") && segments[i+1] != ":organizationId" {
			return false
		}
	}
	return true
}

func AllowAgentRoute(method, fullPath string, write bool) {
	if !agentRouteMethods[method] {
		panic(fmt.Sprintf("AllowAgentRoute: %q is not an uppercase HTTP method", method))
	}
	if !strings.HasPrefix(fullPath, "/api/") {
		panic(fmt.Sprintf("AllowAgentRoute: %q is not an /api/ route", fullPath))
	}
	if write && !namesOrganizationID(fullPath) {
		panic(fmt.Sprintf("AllowAgentRoute: the write route %q names its organization other than :organizationId, which the agent gate checks", fullPath))
	}
	access := agentRead
	if write {
		access = agentWrite
	}
	key := method + " " + fullPath
	agentRoutesMu.Lock()
	defer agentRoutesMu.Unlock()
	if _, listed := agentRoutes[key]; listed {
		panic(fmt.Sprintf("AllowAgentRoute: %s is already in the agent allowlist", key))
	}
	if !write && method != http.MethodGet && method != http.MethodHead {
		panic(fmt.Sprintf("AllowAgentRoute: %s can only be added as a write: an extension's reads are GET or HEAD", key))
	}
	agentRoutes[key] = access
}

var agentRouteMethods = map[string]bool{
	http.MethodGet: true, http.MethodHead: true, http.MethodPost: true, http.MethodPut: true,
	http.MethodPatch: true, http.MethodDelete: true, http.MethodOptions: true,
}

func agentRouteAccess(method, fullPath string) (agentAccess, bool) {
	agentRoutesMu.RLock()
	defer agentRoutesMu.RUnlock()
	access, ok := agentRoutes[method+" "+fullPath]
	return access, ok
}

// AgentRouteKeys lists the allowlist as "METHOD /path" keys, so the route
// tree test can prove every entry names a registered route.
func AgentRouteKeys() []string {
	agentRoutesMu.RLock()
	defer agentRoutesMu.RUnlock()
	keys := make([]string, 0, len(agentRoutes))
	for k := range agentRoutes {
		keys = append(keys, k)
	}
	return keys
}
