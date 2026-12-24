//go:build !telemetry_ch && !transactional_pg && !telemetry_duckdb

package controllers

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/middleware"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
	"github.com/tracewayapp/traceway/backend/v2/app/services"
)

type exploreFixture struct {
	router               *gin.Engine
	org                  int
	web, api, foreign    *models.Project
	member, outsider     string
	now                  time.Time
	traceHex, foreignHex string
}

func (f exploreFixture) call(t *testing.T, token, method, path, body string, into any) int {
	t.Helper()
	request := httptest.NewRequest(method, "/api"+path, strings.NewReader(body))
	request.Header.Set("Content-Type", "application/json")
	request.Header.Set("Authorization", "Bearer "+token)
	response := httptest.NewRecorder()
	f.router.ServeHTTP(response, request)
	if into != nil {
		if err := json.Unmarshal(response.Body.Bytes(), into); err != nil {
			t.Fatalf("%s: %d %s", path, response.Code, response.Body.String())
		}
	}
	return response.Code
}

func (f exploreFixture) overview(t *testing.T, path, fields string, into any) int {
	t.Helper()
	body := fmt.Sprintf(`{"fromDate":%q,"toDate":%q,"from":%[1]q,"to":%[2]q,"pagination":{"page":1,"pageSize":20}%[3]s}`,
		f.now.Add(-time.Hour).Format(time.RFC3339Nano), f.now.Add(time.Minute).Format(time.RFC3339Nano), fields)
	return f.call(t, f.member, http.MethodPost, fmt.Sprintf("/organizations/%d/overview/%s", f.org, path), body, into)
}

func newExploreFixture(t *testing.T) exploreFixture {
	t.Helper()
	setupSetupControllerDB(t)
	initRegistrationJWT(t)
	tx, err := db.DB.Begin()
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Rollback()
	f := exploreFixture{now: time.Now().UTC().Truncate(time.Millisecond), traceHex: strings.Repeat("ab", 16), foreignHex: strings.Repeat("cd", 16)}
	member, org := createSetupTestAccount(t, tx, "member@example.com", "readonly")
	outsider, otherOrg := createSetupTestAccount(t, tx, "outsider@example.com", "owner")
	f.org = org
	for name, target := range map[string]**models.Project{"Web": &f.web, "API": &f.api} {
		if *target, err = transactional.ProjectRepository.CreateWithOrganization(tx, name, "opentelemetry", org); err != nil {
			t.Fatal(err)
		}
	}
	if f.foreign, err = transactional.ProjectRepository.CreateWithOrganization(tx, "Foreign", "opentelemetry", otherOrg); err != nil {
		t.Fatal(err)
	}
	if err := tx.Commit(); err != nil {
		t.Fatal(err)
	}
	if f.member, err = services.GenerateToken(member, "member@example.com"); err != nil {
		t.Fatal(err)
	}
	if f.outsider, err = services.GenerateToken(outsider, "outsider@example.com"); err != nil {
		t.Fatal(err)
	}

	gin.SetMode(gin.TestMode)
	middleware.InitUseAppAuth()
	middleware.InitRequireWriteAccess()
	middleware.InitRequireProjectAccess()
	middleware.InitRequireAdminAccess()
	middleware.InitRequireOrganizationAccess()
	f.router = gin.New()
	RegisterControllers(f.router.Group("/api"))

	at := f.now.Add(-10 * time.Minute)
	span := func(project uuid.UUID, trace, id, parent, service, name string, kind int32, duration time.Duration, attributes map[string]string) models.OtelSpan {
		return models.OtelSpan{Span: models.Span{ProjectId: project, TraceId: trace, SpanId: id, ParentSpanId: parent, Name: name, ServiceName: service,
			SpanKind: kind, StartTime: at, RecordedAt: at, Duration: duration, Attributes: attributes}}
	}
	if _, err := telemetry.OtelSpanRepository.InsertAsync(t.Context(), []models.OtelSpan{
		span(f.web.Id, f.traceHex, "0000000000000001", "", "shop", "POST /pay", 3, time.Second, nil),
		span(f.api.Id, f.traceHex, "0000000000000002", "0000000000000001", "api", "POST /pay", 2, 800*time.Millisecond, nil),
		span(f.api.Id, f.traceHex, "0000000000000003", "0000000000000002", "api", "SELECT", 3, time.Millisecond, map[string]string{"db.system.name": "postgresql", "server.address": "pg"}),
		span(f.api.Id, strings.Repeat("ef", 16), "0000000000000004", "", "api", "GET /health", 2, time.Millisecond, nil),
		span(f.foreign.Id, f.foreignHex, "0000000000000005", "", "secret", "GET /secret", 2, time.Millisecond, nil),
	}); err != nil {
		t.Fatal(err)
	}
	services := map[uuid.UUID]string{f.web.Id: "web", f.api.Id: "api", f.foreign.Id: "secret"}
	record := func(project uuid.UUID, severity uint8, body string) models.LogRecord {
		return models.LogRecord{Id: uuid.New(), ProjectId: project, Timestamp: at, SeverityNumber: severity, Body: body, ServiceName: services[project]}
	}
	if err := telemetry.LogRecordRepository.InsertAsync(t.Context(), []models.LogRecord{
		record(f.web.Id, 9, "clicked pay"), record(f.api.Id, 17, "payment refused"), record(f.api.Id, 9, "payment accepted"), record(f.foreign.Id, 17, "secret payment"),
	}); err != nil {
		t.Fatal(err)
	}
	return f
}

func TestOrganizationExploreAccess(t *testing.T) {
	f := newExploreFixture(t)
	for _, path := range []string{"logs", "logs/histogram", "traces", "service-map"} {
		url := fmt.Sprintf("/organizations/%d/overview/%s", f.org, path)
		if code := f.call(t, f.outsider, http.MethodPost, url, "{}", nil); code != http.StatusForbidden {
			t.Errorf("%s answers %d to someone outside the organization", path, code)
		}
		if code := f.call(t, "nonsense", http.MethodPost, url, "{}", nil); code != http.StatusUnauthorized {
			t.Errorf("%s answers %d without a session", path, code)
		}
		query := `,"queries":[{"name":"queue.depth"}]`
		if code := f.overview(t, path, query+fmt.Sprintf(`,"projectIds":[%q]`, f.foreign.Id), nil); code != http.StatusUnprocessableEntity {
			t.Errorf("%s answers %d for a project of another organization", path, code)
		}
		if code := f.overview(t, path, query, nil); code != http.StatusOK {
			t.Errorf("%s answers %d to a read-only member", path, code)
		}
	}
}

func TestOrganizationLogs(t *testing.T) {
	f := newExploreFixture(t)
	var logs PaginatedResponse[models.LogRecord]
	f.overview(t, "logs", "", &logs)
	if logs.Pagination.Total != 3 || len(logs.Data) != 3 {
		t.Fatalf("logs of both projects and no other: %+v", logs.Pagination)
	}
	f.overview(t, "logs", `,"search":"payment","minSeverity":17`, &logs)
	if len(logs.Data) != 1 || logs.Data[0].Body != "payment refused" || logs.Data[0].ProjectId != f.api.Id {
		t.Fatalf("filtered logs: %+v", logs.Data)
	}
	var volume orgLogsHistogramResponse
	f.overview(t, "logs/histogram", fmt.Sprintf(`,"projectIds":[%q]`, f.web.Id), &volume)
	if volume.Total != 1 || volume.ProjectCounts[f.api.Id] != 2 || volume.ProjectCounts[f.web.Id] != 1 || len(volume.ProjectCounts) != 2 {
		t.Fatalf("the chart follows the selection, the counts cover every project: %+v", volume)
	}
	f.overview(t, "logs", `,"minSeverity":9,"serviceName":"ap","serviceOp":"!~="`, &logs)
	if len(logs.Data) != 1 || logs.Data[0].Body != "clicked pay" {
		t.Fatalf("excluding a service leaves the others: %+v", logs.Data)
	}
	var found struct {
		Suggestions []string `json:"suggestions"`
	}
	f.overview(t, "logs", `,"suggest":{"field":"serviceName"}`, &found)
	if !slices.Equal(found.Suggestions, []string{"api", "web"}) {
		t.Fatalf("suggestions of both projects and no other: %v", found.Suggestions)
	}
	f.overview(t, "logs", fmt.Sprintf(`,"projectIds":[%q],"suggest":{"field":"serviceName"}`, f.web.Id), &found)
	if !slices.Equal(found.Suggestions, []string{"web"}) {
		t.Fatalf("suggestions follow the selected project: %v", found.Suggestions)
	}
	if code := f.overview(t, "logs", fmt.Sprintf(`,"projectIds":[%q],"suggest":{"field":"serviceName"}`, f.foreign.Id), nil); code != http.StatusUnprocessableEntity {
		t.Errorf("suggestions of another organization's project answer %d", code)
	}
	if code := f.call(t, f.member, http.MethodPost, fmt.Sprintf("/organizations/%d/overview/logs", f.org), `{"pagination":{"page":1,"pageSize":20}}`, nil); code != http.StatusUnprocessableEntity {
		t.Errorf("logs without a range answer %d", code)
	}
}

func TestOrganizationTraces(t *testing.T) {
	f := newExploreFixture(t)
	var traces PaginatedResponse[shared.TraceListItem]
	f.overview(t, "traces", "", &traces)
	if traces.Pagination.Total != 1 || traces.Data[0].TraceId != f.traceHex || len(traces.Data[0].Parts) != 2 || traces.Data[0].ProjectId != f.web.Id {
		t.Fatalf("traces across projects: %+v", traces)
	}
	f.overview(t, "traces", `,"scope":"all"`, &traces)
	if traces.Pagination.Total != 2 {
		t.Fatalf("all traces: %+v", traces.Pagination)
	}
	f.overview(t, "traces", `,"status":"error"`, &traces)
	if traces.Pagination.Total != 0 || traces.Data == nil {
		t.Fatalf("an empty page is an empty list: %+v", traces)
	}
	for name, fields := range map[string]string{
		"scope": `,"scope":"some"`, "status": `,"status":"odd"`, "order": `,"orderBy":"name"`, "trace id": `,"traceId":"xyz"`,
		"negative duration": `,"minDurationMs":-1`, "inverted duration": `,"minDurationMs":9,"maxDurationMs":5`,
		"foreign project": fmt.Sprintf(`,"throughProjectId":%q`, f.foreign.Id),
	} {
		if code := f.overview(t, "traces", fields, nil); code != http.StatusUnprocessableEntity {
			t.Errorf("bad %s answers %d", name, code)
		}
	}
	deep := fmt.Sprintf(`{"fromDate":%q,"toDate":%q,"pagination":{"page":501,"pageSize":20}}`, f.now.Add(-time.Hour).Format(time.RFC3339), f.now.Format(time.RFC3339))
	if code := f.call(t, f.member, http.MethodPost, fmt.Sprintf("/organizations/%d/overview/traces", f.org), deep, nil); code != http.StatusUnprocessableEntity {
		t.Errorf("paging past the limit answers %d", code)
	}
}

func TestServiceMapEndpoints(t *testing.T) {
	f := newExploreFixture(t)
	var found shared.ServiceMap
	f.overview(t, "service-map", "", &found)
	if len(found.Nodes) != 3 || len(found.Edges) != 2 {
		t.Fatalf("shop, api and their database: %+v", found)
	}
	path := "/spans/traces/" + f.traceHex + "/service-map?projectId=" + f.api.Id.String()
	at := "&at=" + f.now.Format(time.RFC3339)
	if code := f.call(t, f.member, http.MethodGet, path+at, "", &found); code != http.StatusOK || len(found.Edges) != 2 || found.Edges[0].SpanId == "" {
		t.Fatalf("map of one trace, opened from another project than the one it started in: %d %+v", code, found)
	}
	if code := f.call(t, f.member, http.MethodGet, path, "", nil); code != http.StatusBadRequest {
		t.Errorf("a trace without its time answers %d", code)
	}
	foreign := "/spans/traces/" + f.foreignHex + "/service-map?projectId=" + f.api.Id.String() + at
	if f.call(t, f.member, http.MethodGet, foreign, "", &found); len(found.Nodes) != 0 {
		t.Errorf("a trace of another organization stays out: %+v", found.Nodes)
	}
}
