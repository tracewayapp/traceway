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
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry"
	"github.com/tracewayapp/traceway/backend/v2/app/services"
)

func TestTraceQLSharedDashboardScopeAndLabels(t *testing.T) {
	_, project, now := setupTempoAPI(t)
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
