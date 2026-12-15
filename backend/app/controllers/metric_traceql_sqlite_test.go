//go:build !transactional_pg && !telemetry_ch && !telemetry_duckdb

package controllers

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/dbtest"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry"
	"github.com/tracewayapp/traceway/backend/v2/app/services"
	tracepb "go.opentelemetry.io/proto/otlp/trace/v1"
)

func TestTraceQLWidgetSource(t *testing.T) {
	f := setupAgentFixture(t)
	token := f.pat(t, models.ScopeRead)
	now := time.Now().UTC().Truncate(time.Minute)
	var rows []models.OtelSpan
	for i := 1; i <= 20; i++ {
		span := models.Span{
			ProjectId: f.project.Id, TraceId: fmt.Sprintf("%032x", i), SpanId: "0000000000000001",
			Name: "GET /orders", ServiceName: "api", SpanKind: int32(tracepb.Span_SPAN_KIND_SERVER),
			StartTime: now.Add(-time.Duration(i)*time.Minute + time.Millisecond), Duration: time.Second,
			Attributes: map[string]string{"http.route": "/orders"},
		}
		if i%4 == 0 {
			span.StatusCode = int32(tracepb.Status_STATUS_CODE_ERROR)
		}
		rows = append(rows, models.OtelSpan{Span: span})
	}
	if rejected, err := telemetry.OtelSpanRepository.InsertAsync(t.Context(), rows); err != nil || rejected != 0 {
		t.Fatalf("insert: %v %v", rejected, err)
	}
	if _, err := db.TelemetryDB.Exec("PRAGMA query_only = ON"); err != nil {
		t.Fatal(err)
	}

	req := MetricQueryRequest{
		From: now.Add(-20 * time.Minute), To: now, IntervalMinutes: 10,
		Queries: []MetricQueryItem{
			{Type: "traceql", Query: "{ status = error } | count_over_time() by (resource.service.name)"},
			{Type: "traceql", Query: "{ kind = server && span.http.route != nil } | quantile_over_time(duration, 0.95) by (span.http.route)"},
		},
	}
	post := func(project *models.Project, want int) string {
		t.Helper()
		w := f.do(t, token, http.MethodPost, "/api/metrics/query?projectId="+project.Id.String(), req)
		if w.Code != want {
			t.Fatalf("got %d %s, want %d", w.Code, w.Body, want)
		}
		return w.Body.String()
	}
	post(f.otherProject, http.StatusForbidden)
	body := post(f.project, http.StatusOK)
	var res MetricQueryResponse
	if err := json.Unmarshal([]byte(body), &res); err != nil || len(res.Results) != 2 {
		t.Fatalf("widget: %s (%v)", body, err)
	}
	failures := res.Results[0].Series[`{"resource.service.name"="api"}`]
	if len(failures) != 3 || failures[0].Value != 0 || failures[1].Value != 3 || failures[2].Value != 2 {
		t.Errorf("error counts by service: %v", res.Results[0].Series)
	}
	latency := res.Results[1].Series[`{p="0.95", "span.http.route"="/orders"}`]
	if len(latency) != 2 || latency[0].Value != 1 || latency[1].Value != 1 {
		t.Errorf("p95 by route in seconds: %v", res.Results[1].Series)
	}

	req.WholeRange = true
	req.Queries = []MetricQueryItem{{Type: "traceql", Query: "{ kind = server } | count_over_time()", TagFilters: map[string]string{"server_name": "api"}}}
	if body := post(f.project, http.StatusOK); !strings.Contains(body, `"value":20`) {
		t.Errorf("whole range with instance filter: %s", body)
	}
	req.Queries[0].TagFilters["server_name"] = "web"
	if body := post(f.project, http.StatusOK); strings.Contains(body, `"value"`) {
		t.Errorf("another instance: %s", body)
	}
	req.Queries[0].Query = "{ }"
	if body := post(f.project, http.StatusUnprocessableEntity); !strings.Contains(body, "metrics query") {
		t.Errorf("search query as a widget: %s", body)
	}
}

func TestTraceQLSharedDashboardScopeAndLabels(t *testing.T) {
	dbtest.SetupSQLite(t)
	project, now := uuid.New(), time.Now().UTC().Truncate(time.Minute)
	var rows []models.OtelSpan
	for i, service := range []string{"private-api", "private-worker"} {
		trace := fmt.Sprintf("%032x", i+100)
		root := models.Span{ProjectId: project, TraceId: trace, SpanId: "0000000000000001", Name: service, ServiceName: service,
			StartTime: now.Add(-time.Minute), Duration: time.Second, Attributes: map[string]string{"account": "two"}}
		child := models.Span{ProjectId: project, TraceId: trace, SpanId: "0000000000000002", ParentSpanId: root.SpanId, Name: "inside",
			StartTime: root.StartTime.Add(time.Millisecond), Duration: time.Millisecond, Attributes: map[string]string{"account": "one", "first": "", "second": ""}}
		rows = append(rows, models.OtelSpan{Span: root}, models.OtelSpan{Span: child})
	}
	if rejected, err := telemetry.OtelSpanRepository.InsertAsync(t.Context(), rows); err != nil || rejected != 0 {
		t.Fatalf("insert: %v %v", rejected, err)
	}
	widget := models.DashboardWidget{WidgetType: "line_chart", Config: json.RawMessage(`{"sources":[
        {"type":"traceql","query":"{} | count_over_time() by (trace:rootName,trace:rootService)","tagFilters":{"account":"two"}},
        {"type":"traceql","query":"{} | compare({})"}
    ]}`)}
	view := services.DashboardEmbedView{From: now.Add(-time.Hour), To: now, TagFilters: map[string]string{"account": "one"}}
	req, err := embedWidgetQuery(widget, view)
	if err != nil {
		t.Fatal(err)
	}
	w := httptest.NewRecorder()
	ctx, _ := gin.CreateTestContext(w)
	ctx.Request = httptest.NewRequest(http.MethodGet, "/", nil)
	executeMetricQuery(ctx, project, req)
	var result MetricQueryResponse
	if err := json.Unmarshal(w.Body.Bytes(), &result); err != nil || w.Code != http.StatusOK || len(result.Results) != 2 {
		t.Fatalf("widget: %d %s", w.Code, w.Body)
	}
	if strings.Contains(w.Body.String(), "private-") || strings.Contains(w.Body.String(), "count_over_time") {
		t.Fatalf("a root or the stored query escaped the signed scope: %s", w.Body)
	}
	var total float64
	for _, sample := range result.Results[0].Series["__all__"] {
		total += sample.Value
	}
	if len(result.Results[0].Series) != 1 || total != 2 {
		t.Fatalf("scoped input: %v", result.Results[0].Series)
	}
	for _, key := range []string{"span.first", "span.second"} {
		var found int
		for label := range result.Results[1].Series {
			if strings.Contains(label, key) {
				found++
			}
		}
		if found != 2 {
			t.Errorf("%s: expected both the empty string and its total, got %d", key, found)
		}
	}
}
