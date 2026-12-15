package client

import (
	"context"
	"encoding/json"
	"net/http"
	"strings"
	"testing"
)

func TestAlertingConfigurationRouting(t *testing.T) {
	var got string
	srv := newTestServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		got = r.Method + " " + r.URL.Path
		if r.URL.Query().Get("projectId") != "project" {
			t.Error("missing project authorization context")
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{}`))
	}))
	defer srv.Close()
	c := New(srv.URL)
	for _, op := range AlertingOperations() {
		req := AlertingRequest{ProjectID: "project", OrganizationID: "7", ID: 3, ChildID: 4, From: "2026-01-01T00:00:00Z", To: "2026-01-02T00:00:00Z"}
		if op.Body {
			req.Body = alertingTestBody(op.Resource, op.Action)
		}
		_, err := c.ConfigureAlerting(context.Background(), op.Resource, op.Action, req)
		if err != nil {
			t.Fatalf("%s %s: %v", op.Resource, op.Action, err)
		}
		want := op.Method + " " + strings.NewReplacer("{organizationId}", "7", "{id}", "3", "{childId}", "4").Replace(op.Path)
		if got != want {
			t.Errorf("got %s want %s", got, want)
		}
	}
}
func alertingTestBody(resource, action string) json.RawMessage {
	if action == "set-members" {
		return json.RawMessage(`{"userIds":[]}`)
	}
	if action == "set-projects" {
		return json.RawMessage(`{"projectIds":[]}`)
	}
	if action == "create-override" {
		return json.RawMessage(`{"userId":1,"startAt":"2026-01-01T00:00:00Z","endAt":"2026-01-02T00:00:00Z"}`)
	}
	if action == "verify" {
		return json.RawMessage(`{"code":"123456"}`)
	}
	if resource == "slos" && action == "preview" {
		return json.RawMessage(`{"sliKind":"session","sliConfig":{}}`)
	}
	if resource == "slos" && action == "series" {
		return json.RawMessage(`{"fromDate":"2026-01-01T00:00:00Z","toDate":"2026-01-02T00:00:00Z"}`)
	}
	if resource == "status-pages" && action == "update" {
		return json.RawMessage(`{"name":"Acme status","slug":"acme-status","checkIds":[3],"expectedUpdatedAt":"2026-01-01T00:00:00.123456Z"}`)
	}
	return json.RawMessage(map[string]string{
		"monitors": `{"name":"Health","checkType":"http","intervalSeconds":60,"timeoutSeconds":5,"failureThreshold":2,"config":{"url":"https://example.com/health"}}`,
		"channels": `{"name":"Ops","channelType":"email","config":{}}`,
		"alerts":   `{"name":"Errors","channelId":1,"ruleType":"new_exception","config":{}}`,
		"teams":    `{"name":"Ops"}`, "schedules": `{"teamId":1,"name":"Primary","timezone":"UTC","definition":{}}`,
		"escalation-policies": `{"name":"Primary","definition":{}}`, "contact-methods": `{"methodType":"email","config":{}}`,
		"notification-chains": `{"high":[],"low":[]}`, "notification-history": `{"pagination":{"page":1,"pageSize":20}}`,
		"slos":         `{"name":"Checkout","sliKind":"endpoint","sliConfig":{"endpoint":"POST /api/checkout","good":"availability"},"targetPercent":99.9,"windowDays":30}`,
		"status-pages": `{"name":"Acme status","slug":"acme-status","isPublic":true,"checkIds":[3],"description":"Availability","customDomain":""}`,
	}[resource])
}
func TestAlertingConfigurationValidation(t *testing.T) {
	for _, tc := range []struct {
		resource, action, body string
		valid                  bool
	}{
		{"channels", "create", `{"name":"Ops","channelType":"email","config":{},"enabled":false}`, true},
		{"contact-methods", "update", `{"enabled":false}`, true},
		{"contact-methods", "update", `{}`, false},
		{"contact-methods", "verify", `{"code":"not-a-code"}`, false},
		{"contact-methods", "verify", `{"code":"１２３４５６"}`, false},
		{"contact-methods", "verify", `{"code":"123456"}`, true},
		{"channels", "create", `{"name":123,"channelType":"email","config":{}}`, false},
		{"channels", "create", `{"name":"Ops","channelType":"email","config":"secret"}`, false},
		{"teams", "set-members", `{"userIds":[0]}`, false},
		{"notification-chains", "replace", `{"high":[],"low":[]}`, true},
		{"notification-chains", "replace", `{"high":[{"contactMethodId":1,"delayMInutes":5}],"low":[]}`, false},
		{"notification-chains", "replace", `{"high":[{"id":2,"contactMethodId":1,"delayMinutes":5}],"low":[]}`, true},
		{"notification-chains", "replace", `{"high":[]}`, false},
		{"notification-chains", "replace", `{"high":[{"contactMethodId":1,"delayMinutes":121}],"low":[]}`, false},
		{"notification-history", "list", `{"pagination":{"page":1,"pageSize":0}}`, false},
		{"teams", "create", `{"name":"Ops","unknown":true}`, false},
		{"slos", "create", `{"name":"INP","sliKind":"metric","sliConfig":{"metricName":"browser.web_vital.inp","aggregation":"distribution","operator":"lte","threshold":200},"targetPercent":90,"windowDays":30,"bucketMinutes":1}`, true},
		{"slos", "preview", `{"sliKind":"metric","sliConfig":{"type":"promql","query":"sum(up)","operator":"gt","threshold":0},"bucketMinutes":5}`, true},
		{"slos", "create", `{"name":"Errors","sliKind":"metric","sliConfig":{"type":"logql","query":"sum(count_over_time({service_name=\"api\"}[$__auto]))","operator":"lt","threshold":10},"bucketMinutes":5,"targetPercent":99,"windowDays":7}`, true},
		{"slos", "create", `{"name":"INP","sliKind":"metric","sliConfig":{},"targetPercent":90,"windowDays":30}`, false},
		{"slos", "create", `{"name":"Crash free","sliKind":"session","sliConfig":{},"targetPercent":100,"windowDays":30}`, false},
		{"slos", "create", `{"name":"Crash free","sliKind":"session","sliConfig":{},"targetPercent":99.5,"windowDays":14}`, false},
		{"slos", "update", `{"name":"Crash free","sliKind":"sessions","sliConfig":{},"targetPercent":99.5,"windowDays":30}`, false},
		{"slos", "update", `{"name":"Crash free","sliKind":"session","sliConfig":{},"targetPercent":99.5}`, false},
		{"slos", "preview", `{"sliKind":"session","sliConfig":{},"name":"not a preview field"}`, false},
		{"slos", "series", `{"fromDate":"2026-01-01T00:00:00Z","toDate":"2026-01-02T00:00:00Z","intervalMinutes":0}`, false},
		{"slos", "series", `{"fromDate":"2026-01-02T00:00:00Z","toDate":"2026-01-01T00:00:00Z"}`, false},
		{"slos", "series", `{"fromDate":"yesterday","toDate":"2026-01-01T00:00:00Z"}`, false},
		{"slos", "create", `{"name":"Checkout","sliKind":"endpoint","sliConfig":{"endpoint":"POST /api/checkout","good":"latency","latencyThresholdMs":300},"targetPercent":99,"windowDays":7}`, true},
		{"slos", "create", `{"name":"Checkout","sliKind":"endpoint","sliConfig":{"endpoint":"POST /api/checkout","good":"availability","tags":{"env":"prod"}},"targetPercent":99,"windowDays":7}`, false},
		{"slos", "preview", `{"sliKind":"metric","sliConfig":{"metricName":"queue.depth","aggregation":"max","operator":"lt","threshold":100,"tag":{"queue":"mail"}},"bucketMinutes":5}`, false},
		{"status-pages", "create", `{"name":"Acme status","slug":"acme-status","checkIds":[3]}`, true},
		{"status-pages", "create", `{"name":"Acme status","slug":"acme-status","checkIds":[3],"expectedUpdatedAt":"2026-01-01T00:00:00Z"}`, false},
		{"status-pages", "update", `{"name":"Acme status","slug":"acme-status","checkIds":[3]}`, false},
		{"status-pages", "update", `{"name":"Acme status","slug":"acme-status","checkIds":[3],"expectedUpdatedAt":"invalid"}`, false},
		{"status-pages", "update", `{"name":"Acme status","slug":"acme-status","checkIds":[3],"expectedUpdatedAt":null}`, false},
		{"status-pages", "create", `{"name":"Acme status","slug":"acme-status","checkIds":[3],"isPublic":true,"description":"Availability","customDomain":"status.acme.com"}`, true},
		{"status-pages", "create", `{"name":"Acme status","slug":"acme-status","checkIds":[3],"isPublic":false,"customDomain":""}`, true},
		{"status-pages", "create", `{"name":"Acme status","slug":"acme-status"}`, false},
		{"status-pages", "create", `{"name":"Acme status","slug":"acme-status","checkIds":[]}`, false},
		{"status-pages", "create", `{"name":"Acme status","slug":"acme-status","checkIds":[0]}`, false},
		{"status-pages", "update", `{"expectedUpdatedAt":"2026-01-01T00:00:00Z","name":"Acme status","slug":"acme-status","checkIds":["3"]}`, false},
		{"status-pages", "update", `{"expectedUpdatedAt":"2026-01-01T00:00:00Z","name":"Acme status","slug":"acme-status","checkIds":[3.5]}`, false},
		{"status-pages", "update", `{"expectedUpdatedAt":"2026-01-01T00:00:00Z","name":"Acme status","slug":"acme-status","checkIds":3}`, false},
		{"status-pages", "update", `{"expectedUpdatedAt":"2026-01-01T00:00:00Z","name":"Acme status","slug":"acme-status","checkIds":[3],"isPublic":"true"}`, false},
		{"status-pages", "update", `{"expectedUpdatedAt":"2026-01-01T00:00:00Z","name":"Acme status","slug":"","checkIds":[3]}`, false},
		{"status-pages", "update", `{"expectedUpdatedAt":"2026-01-01T00:00:00Z","name":"Acme status","slug":"acme-status","checkIds":[3],"logoKey":"x"}`, false},
	} {
		req := AlertingRequest{ProjectID: "project", OrganizationID: "1", ID: 1, Body: json.RawMessage(tc.body)}
		if err := ValidateAlertingRequest(tc.resource, tc.action, req); (err == nil) != tc.valid {
			t.Errorf("%s %s %s valid=%v: %v", tc.resource, tc.action, tc.body, tc.valid, err)
		}
	}
	for _, req := range []AlertingRequest{{}, {ProjectID: "p", OrganizationID: "../1"}, {ProjectID: "p", OrganizationID: "0"}} {
		if err := ValidateAlertingRequest("teams", "list", req); err == nil {
			t.Errorf("accepted invalid request: %+v", req)
		}
	}
	if err := ValidateAlertingRequest("anything", "delete", AlertingRequest{ProjectID: "p"}); err == nil {
		t.Error("unallowlisted operation accepted")
	}
	// A page shows at most 50 monitors; the server would answer 422 for more.
	tooMany := `{"name":"Acme status","slug":"acme-status","checkIds":[` + strings.Repeat("1,", 50) + `1]}`
	if err := ValidateAlertingRequest("status-pages", "create", AlertingRequest{ProjectID: "p", OrganizationID: "1", Body: json.RawMessage(tooMany)}); err == nil || err.Error() != "checkIds must be an array of 1 to 50 monitor IDs" {
		t.Errorf("expected checkIds limit error for 51 IDs, got %v", err)
	}
	if err := ValidateAlertingRequest("status-pages", "list", AlertingRequest{ProjectID: "p", OrganizationID: "1"}); err != nil {
		t.Errorf("status-pages list rejected: %v", err)
	}
	if err := ValidateAlertingRequest("status-pages", "create", AlertingRequest{ProjectID: "p", OrganizationID: "1", Body: json.RawMessage(`{"name":"Acme status","slug":"acme-status","checkIds":[]}`)}); err == nil {
		t.Error("empty checkIds accepted")
	}
}
