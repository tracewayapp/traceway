package middleware

import (
	"net/http"
	"strings"
	"testing"
)

func allowAgentRoutePanic(method, path string, write bool) (message string) {
	defer func() {
		if r := recover(); r != nil {
			message, _ = r.(string)
			if message == "" {
				message = "panicked"
			}
		}
	}()
	AllowAgentRoute(method, path, write)
	return ""
}

func TestAllowAgentRoute(t *testing.T) {
	const added = "/api/organizations/:organizationId/extension"
	t.Cleanup(func() {
		agentRoutesMu.Lock()
		delete(agentRoutes, "GET "+added)
		agentRoutesMu.Unlock()
	})

	if msg := allowAgentRoutePanic(http.MethodGet, added, false); msg != "" {
		t.Fatalf("a new route was refused: %s", msg)
	}
	if access, ok := agentRouteAccess(http.MethodGet, added); !ok || access != agentRead {
		t.Errorf("the added route = %v, %v", access, ok)
	}

	for _, tc := range []struct {
		name, method, path string
		write              bool
		want               string
	}{
		// An extension must never turn a built-in write into a read.
		{"built-in route", http.MethodPost, "/api/pages/:id/resolve", false, "already in the agent allowlist"},
		{"added twice", http.MethodGet, added, true, "already in the agent allowlist"},
		{"lowercase method", "get", "/api/extension", false, "not an uppercase HTTP method"},
		{"unknown method", "FETCH", "/api/extension", false, "not an uppercase HTTP method"},
		{"path outside /api/", http.MethodGet, "/organizations/:organizationId/extension", false, "not an /api/ route"},
		// A mutating method added as a read would skip the write scope, Agent Access and the audit log.
		{"mutating method as a read", http.MethodPut, "/api/organizations/:organizationId/extension", false, "can only be added as a write"},
		// The gate compares only :organizationId with the project's organization.
		{"write naming the organization :id", http.MethodPut, "/api/organizations/:id/extension", true, "other than :organizationId"},
		{"write naming the organization with a longer name", http.MethodPut, "/api/organizations/:organizationIdOther/extension", true, "other than :organizationId"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			if msg := allowAgentRoutePanic(tc.method, tc.path, tc.write); !strings.Contains(msg, tc.want) {
				t.Errorf("panic = %q, want one containing %q", msg, tc.want)
			}
		})
	}
	if access, _ := agentRouteAccess(http.MethodPost, "/api/pages/:id/resolve"); access != agentWrite {
		t.Error("a refused registration changed a built-in route")
	}
}
