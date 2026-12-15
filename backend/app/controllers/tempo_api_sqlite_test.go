//go:build !transactional_pg && !telemetry_ch && !telemetry_duckdb

package controllers

import (
	"context"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/config"
	"github.com/tracewayapp/traceway/backend/v2/app/dbtest"
	"github.com/tracewayapp/traceway/backend/v2/app/middleware"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry"
	"github.com/tracewayapp/traceway/backend/v2/app/tracequery"
	commonpb "go.opentelemetry.io/proto/otlp/common/v1"
	resourcepb "go.opentelemetry.io/proto/otlp/resource/v1"
	tracepb "go.opentelemetry.io/proto/otlp/trace/v1"
	"google.golang.org/protobuf/encoding/protowire"
	"google.golang.org/protobuf/proto"
)

func tempoString(k, v string) *commonpb.KeyValue {
	return &commonpb.KeyValue{Key: k, Value: &commonpb.AnyValue{Value: &commonpb.AnyValue_StringValue{StringValue: v}}}
}

// setupTempoAPI stores 20 requests of the api over the last 20 minutes, one a
// minute: a server span and a database call under it, which fails every fourth
// request.
func setupTempoAPI(t *testing.T) (*gin.Engine, uuid.UUID, time.Time) {
	t.Helper()
	dbtest.SetupSQLite(t)
	previous := config.Config
	config.Config = &config.Cfg{}
	t.Cleanup(func() { config.Config = previous })
	gin.SetMode(gin.TestMode)
	projectId := uuid.New()
	now := time.Now().UTC().Truncate(time.Minute)

	var rows []models.OtelSpan
	for i := 0; i < 20; i++ {
		start := now.Add(-20 * time.Minute).Add(time.Duration(i) * time.Minute)
		traceId := fmt.Sprintf("%032x", i+1)
		tid, _ := hex.DecodeString(traceId)
		for j, name := range []string{"GET /orders", "SELECT"} {
			sid := []byte{0, 0, 0, 0, 0, 0, byte(i + 1), byte(j + 1)}
			span := &tracepb.Span{TraceId: tid, SpanId: sid, Name: name, Kind: tracepb.Span_SPAN_KIND_SERVER,
				StartTimeUnixNano: uint64(start.Add(time.Duration(j) * time.Millisecond).UnixNano()),
				EndTimeUnixNano:   uint64(start.Add(time.Duration(j)*time.Millisecond + time.Duration(10*(i+1))*time.Millisecond).UnixNano()),
				Attributes:        []*commonpb.KeyValue{tempoString("http.route", "/orders")}}
			if j == 1 {
				span.ParentSpanId = []byte{0, 0, 0, 0, 0, 0, byte(i + 1), 1}
				span.Kind = tracepb.Span_SPAN_KIND_CLIENT
				span.Attributes = []*commonpb.KeyValue{tempoString("db.system", "postgresql")}
				if i%4 == 0 {
					span.Status = &tracepb.Status{Code: tracepb.Status_STATUS_CODE_ERROR}
				}
			}
			ctx := &tracepb.ResourceSpans{Resource: &resourcepb.Resource{Attributes: []*commonpb.KeyValue{tempoString("service.name", "api")}},
				ScopeSpans: []*tracepb.ScopeSpans{{Scope: &commonpb.InstrumentationScope{Name: "test"}}}}
			at := time.Unix(0, int64(span.StartTimeUnixNano)).UTC()
			rows = append(rows, models.OtelSpan{OTLP: span, Context: ctx, Span: models.Span{ProjectId: projectId, TraceId: traceId,
				SpanId: hex.EncodeToString(sid), ParentSpanId: hex.EncodeToString(span.ParentSpanId), Name: name, StartTime: at, RecordedAt: at,
				Duration: time.Duration(span.EndTimeUnixNano - span.StartTimeUnixNano), SpanKind: int32(span.Kind),
				StatusCode: int32(span.GetStatus().GetCode()), ServiceName: "api", ScopeName: "test"}})
		}
	}
	if _, err := telemetry.OtelSpanRepository.InsertAsync(context.Background(), rows); err != nil {
		t.Fatal(err)
	}

	withProject := func(c *gin.Context) { c.Set(middleware.ProjectIdContextKey, projectId) }
	router := gin.New()
	api := router.Group("/api/tempo/:projectId/api", middleware.TempoErrors, func(c *gin.Context) {
		if c.GetHeader("Authorization") == "Bearer wrong" {
			c.AbortWithStatusJSON(http.StatusForbidden, gin.H{"error": "Access denied"})
		}
	}, withProject)
	api.GET("/echo", TempoAPIController.Echo)
	api.GET("/status/buildinfo", TempoAPIController.BuildInfo)
	api.GET("/search", TempoAPIController.Search)
	api.GET("/search/tags", TempoAPIController.SearchTags)
	api.GET("/v2/search/tags", TempoAPIController.SearchTagsV2)
	api.GET("/search/tag/:name/values", TempoAPIController.TagValues)
	api.GET("/v2/search/tag/:name/values", TempoAPIController.TagValuesV2)
	api.GET("/traces/:traceId", TempoAPIController.TraceByID)
	api.GET("/v2/traces/:traceId", TempoAPIController.TraceByIDV2)
	api.GET("/metrics/query_range", TempoAPIController.MetricsQueryRange)
	api.GET("/metrics/query", TempoAPIController.MetricsQuery)
	router.POST("/api/metrics/query", withProject, MetricQueryController.Query)
	return router, projectId, now
}

func tempoGet(t *testing.T, router *gin.Engine, projectId uuid.UUID, path string, params url.Values, header ...string) (int, string) {
	t.Helper()
	target := "/api/tempo/" + projectId.String() + "/api" + path
	if len(params) > 0 {
		target += "?" + params.Encode()
	}
	req := httptest.NewRequest(http.MethodGet, target, nil)
	for i := 0; i+1 < len(header); i += 2 {
		req.Header.Set(header[i], header[i+1])
	}
	w := httptest.NewRecorder()
	router.ServeHTTP(w, req)
	return w.Code, w.Body.String()
}

func TestTempoAPISearch(t *testing.T) {
	router, projectId, now := setupTempoAPI(t)
	unix := func(t time.Time) string { return strconv.FormatInt(t.Unix(), 10) }
	code, body := tempoGet(t, router, projectId, "/search", url.Values{
		"q": {`{ resource.service.name = "api" && status = error } | select(span.db.system)`}, "start": {unix(now.Add(-time.Hour))}, "end": {unix(now)}, "limit": {"2"}, "spss": {"1"},
	})
	if code != http.StatusOK {
		t.Fatalf("%d %s", code, body)
	}
	var res struct {
		Traces []struct {
			TraceID         string `json:"traceID"`
			RootServiceName string `json:"rootServiceName"`
			RootTraceName   string `json:"rootTraceName"`
			DurationMs      int64  `json:"durationMs"`
			SpanSets        []struct {
				Matched int `json:"matched"`
				Spans   []struct {
					SpanID     string `json:"spanID"`
					Name       string `json:"name"`
					Attributes []struct {
						Key   string         `json:"key"`
						Value map[string]any `json:"value"`
					} `json:"attributes"`
				} `json:"spans"`
			} `json:"spanSets"`
			ServiceStats map[string]struct {
				SpanCount  int `json:"spanCount"`
				ErrorCount int `json:"errorCount"`
			} `json:"serviceStats"`
		} `json:"traces"`
		Metrics struct {
			InspectedTraces int64 `json:"inspectedTraces"`
		} `json:"metrics"`
	}
	if err := json.Unmarshal([]byte(body), &res); err != nil {
		t.Fatal(err)
	}
	if len(res.Traces) != 2 || res.Metrics.InspectedTraces == 0 {
		t.Fatalf("search: %s", body)
	}
	// The newest failure is request 16.
	tr := res.Traces[0]
	if tr.TraceID != fmt.Sprintf("%032x", 17) || tr.RootServiceName != "api" || tr.RootTraceName != "GET /orders" || tr.DurationMs != 171 {
		t.Errorf("trace %+v", tr)
	}
	if tr.ServiceStats["api"].SpanCount != 2 || tr.ServiceStats["api"].ErrorCount != 1 {
		t.Errorf("service stats %+v", tr.ServiceStats)
	}
	if len(tr.SpanSets) != 1 || tr.SpanSets[0].Matched != 1 || tr.SpanSets[0].Spans[0].Name != "SELECT" {
		t.Fatalf("spansets %+v", tr.SpanSets)
	}
	attrs := map[string]any{}
	for _, a := range tr.SpanSets[0].Spans[0].Attributes {
		attrs[a.Key] = a.Value["stringValue"]
	}
	if attrs["db.system"] != "postgresql" || attrs["service.name"] != "api" {
		t.Errorf("attributes %v", attrs)
	}

	// The search before TraceQL: tags and durations.
	code, body = tempoGet(t, router, projectId, "/search", url.Values{"tags": {"db.system=GrEs"}, "minDuration": {"151ms"}, "start": {unix(now.Add(-time.Hour))}, "end": {unix(now)}})
	if code != http.StatusOK || strings.Count(body, `"traceID"`) != 6 {
		t.Errorf("tag search %d: %s", code, body)
	}

	code, body = tempoGet(t, router, projectId, "/search", url.Values{"q": {`{ .a = }`}})
	if code != http.StatusBadRequest || !strings.Contains(body, "parse error") || strings.HasPrefix(body, "{") {
		t.Errorf("a bad query must be a plain-text 400: %d %s", code, body)
	}
	code, body = tempoGet(t, router, projectId, "/search", nil, "Authorization", "Bearer wrong")
	if code != http.StatusForbidden || body != "Access denied" {
		t.Errorf("middleware error: %d %s", code, body)
	}
}

func TestTempoAPITraceByID(t *testing.T) {
	router, projectId, now := setupTempoAPI(t)
	code, body := tempoGet(t, router, projectId, "/traces/5", nil)
	if code != http.StatusOK {
		t.Fatalf("%d %s", code, body)
	}
	var v1 struct {
		Batches []json.RawMessage `json:"batches"`
	}
	if err := json.Unmarshal([]byte(body), &v1); err != nil || len(v1.Batches) != 1 || !strings.Contains(body, `"SELECT"`) {
		t.Fatalf("v1 JSON: %s", body)
	}

	req := httptest.NewRequest(http.MethodGet, "/api/tempo/"+projectId.String()+"/api/v2/traces/00000000000000000000000000000005", nil)
	req.Header.Set("Accept", "application/protobuf")
	w := httptest.NewRecorder()
	router.ServeHTTP(w, req)
	if w.Code != http.StatusOK || w.Header().Get("Content-Type") != "application/protobuf" {
		t.Fatalf("%d %s", w.Code, w.Header().Get("Content-Type"))
	}
	num, typ, n := protowire.ConsumeTag(w.Body.Bytes())
	if num != 1 || typ != protowire.BytesType {
		t.Fatalf("the trace must be field 1, got %d", num)
	}
	inner, _ := protowire.ConsumeBytes(w.Body.Bytes()[n:])
	var data tracepb.TracesData
	if err := proto.Unmarshal(inner, &data); err != nil {
		t.Fatal(err)
	}
	if len(data.ResourceSpans) != 1 || len(data.ResourceSpans[0].ScopeSpans) != 1 || len(data.ResourceSpans[0].ScopeSpans[0].Spans) != 2 {
		t.Fatalf("both spans under one resource and scope: %v", &data)
	}

	if code, body := tempoGet(t, router, projectId, "/v2/traces/ff", nil); code != http.StatusNotFound || body != "trace not found" {
		t.Errorf("missing trace: %d %s", code, body)
	}
	if code, _ := tempoGet(t, router, projectId, "/traces/xyz", nil); code != http.StatusBadRequest {
		t.Errorf("invalid id: %d", code)
	}
	params := url.Values{"start": {now.Add(-tracequery.MaxRange - time.Second).Format(time.RFC3339)}, "end": {now.Format(time.RFC3339)}}
	if code, _ := tempoGet(t, router, projectId, "/v2/traces/5", params); code != http.StatusBadRequest {
		t.Errorf("oversized trace lookup: %d", code)
	}
}

func TestTempoAPITags(t *testing.T) {
	router, projectId, _ := setupTempoAPI(t)
	for _, path := range []string{"/v2/search/tags", "/search/tag/status/values", "/v2/search/tag/name/values"} {
		if status, body := tempoGet(t, router, projectId, path, url.Values{"scope": {"intrinsic"}, "q": {`{trace:rootName="checkout"}`}}); status != http.StatusBadRequest {
			t.Errorf("%s accepted a trace-level tag filter: %d %s", path, status, body)
		}
	}
	for _, path := range []string{"/v2/search/tags", "/search/tag/status/values", "/v2/search/tag/kind/values"} {
		if status, body := tempoGet(t, router, projectId, path, url.Values{"q": {"{} | rate()"}}); status != http.StatusBadRequest {
			t.Errorf("%s accepted a metrics query: %d %s", path, status, body)
		}
	}
	for _, tc := range []struct{ tag, query, want string }{
		{"status", "{status=error}", `{"tagValues":["error"]}`},
		{"kind", "{kind=client}", `{"tagValues":["client"]}`},
		{"kind", "{kind=consumer}", `{"tagValues":[]}`},
	} {
		if status, body := tempoGet(t, router, projectId, "/search/tag/"+tc.tag+"/values", url.Values{"q": {tc.query}}); status != http.StatusOK || body != tc.want {
			t.Errorf("%s returned %d %s", tc.query, status, body)
		}
	}
	code, body := tempoGet(t, router, projectId, "/v2/search/tags", nil)
	if code != http.StatusOK || !strings.Contains(body, `{"name":"span","tags":["db.system","http.route"]}`) ||
		!strings.Contains(body, `{"name":"resource","tags":["service.name"]}`) || !strings.Contains(body, `"rootServiceName"`) {
		t.Errorf("v2 tags %d: %s", code, body)
	}
	code, body = tempoGet(t, router, projectId, "/search/tags", url.Values{"scope": {"span"}})
	if code != http.StatusOK || body != `{"tagNames":["db.system","http.route"]}` {
		t.Errorf("v1 tags %d: %s", code, body)
	}
	code, body = tempoGet(t, router, projectId, "/v2/search/tag/name/values", url.Values{"q": {`{ kind = client }`}})
	if code != http.StatusOK || !strings.Contains(body, `"tagValues":[{"type":"string","value":"SELECT"}]`) {
		t.Errorf("v2 values %d: %s", code, body)
	}
	code, body = tempoGet(t, router, projectId, "/search/tag/service.name/values", nil)
	if code != http.StatusOK || body != `{"tagValues":["api"]}` {
		t.Errorf("v1 values %d: %s", code, body)
	}
	if code, body := tempoGet(t, router, projectId, "/echo", nil); code != http.StatusOK || body != "echo" {
		t.Errorf("echo %d %s", code, body)
	}
	if code, body := tempoGet(t, router, projectId, "/status/buildinfo", nil); code != http.StatusOK || !strings.Contains(body, tempoCompatibleVersion) {
		t.Errorf("buildinfo %d %s", code, body)
	}
}

func TestTempoAPIMetrics(t *testing.T) {
	router, projectId, now := setupTempoAPI(t)
	unix := func(t time.Time) string { return strconv.FormatInt(t.Unix(), 10) }
	for step, want := range map[string]int{"0.0005": http.StatusBadRequest, "0.001": http.StatusOK} {
		code, body := tempoGet(t, router, projectId, "/metrics/query_range", url.Values{
			"q": {"{} | count_over_time()"}, "start": {unix(now.Add(-time.Second))}, "end": {unix(now)}, "step": {step},
		})
		if code != want {
			t.Errorf("step %s: %d %s", step, code, body)
		}
	}
	code, body := tempoGet(t, router, projectId, "/metrics/query_range", url.Values{
		"q": {`{ kind = client } | count_over_time() by (status)`}, "start": {unix(now.Add(-10 * time.Minute))}, "end": {unix(now)}, "step": {"10m"},
	})
	if code != http.StatusOK {
		t.Fatalf("%d %s", code, body)
	}
	var res struct {
		Series []struct {
			Labels []struct {
				Key   string         `json:"key"`
				Value map[string]any `json:"value"`
			} `json:"labels"`
			Samples []struct {
				TimestampMs string  `json:"timestampMs"`
				Value       float64 `json:"value"`
			} `json:"samples"`
		} `json:"series"`
	}
	if err := json.Unmarshal([]byte(body), &res); err != nil {
		t.Fatal(err)
	}
	got := map[string]string{}
	for _, s := range res.Series {
		var samples []string
		for _, sample := range s.Samples {
			samples = append(samples, fmt.Sprint(sample.Value))
		}
		var key []string
		for _, l := range s.Labels {
			key = append(key, fmt.Sprintf("%s=%v", l.Key, l.Value["stringValue"]))
		}
		got[strings.Join(key, ",")] = strings.Join(samples, ",")
	}
	// Requests 0 to 9 ran in the ten minutes before the first sample, 10 to 19
	// before the second; 0, 4, 8, 12 and 16 failed.
	if got["status=error"] != "3,2" || got["status=unset"] != "7,8" {
		t.Errorf("series %v", got)
	}

	// The range is open below: the request at its start is left out.
	code, body = tempoGet(t, router, projectId, "/metrics/query", url.Values{"q": {`{ kind = server } | rate()`}, "start": {unix(now.Add(-20 * time.Minute))}, "end": {unix(now)}})
	if code != http.StatusOK || !strings.Contains(body, `"value":0.015833333333333335`) {
		t.Errorf("instant %d: %s", code, body)
	}
	if code, body := tempoGet(t, router, projectId, "/metrics/query_range", url.Values{"q": {`{ }`}}); code != http.StatusBadRequest || !strings.Contains(body, "metrics function") {
		t.Errorf("a search query on the metrics API: %d %s", code, body)
	}
}

func TestTraceQLWidgetSource(t *testing.T) {
	router, _, now := setupTempoAPI(t)
	post := func(body string) (int, string) {
		req := httptest.NewRequest(http.MethodPost, "/api/metrics/query", strings.NewReader(body))
		req.Header.Set("Content-Type", "application/json")
		w := httptest.NewRecorder()
		router.ServeHTTP(w, req)
		return w.Code, w.Body.String()
	}
	from, to := now.Add(-20*time.Minute).Format(time.RFC3339), now.Format(time.RFC3339)
	code, body := post(`{"from":"` + from + `","to":"` + to + `","intervalMinutes":10,"queries":[{"type":"traceql","query":"{ status = error } | count_over_time() by (resource.service.name)"}]}`)
	if code != http.StatusOK || !strings.Contains(body, `resource.service.name\"=\"api\"`) {
		t.Fatalf("%d %s", code, body)
	}
	var res MetricQueryResponse
	if err := json.Unmarshal([]byte(body), &res); err != nil {
		t.Fatal(err)
	}
	total := 0.0
	for _, points := range res.Results[0].Series {
		for _, p := range points {
			total += p.Value
		}
	}
	// The first sample looks back one interval before the range.
	if total != 5 {
		t.Errorf("the failures: %v in %s", total, body)
	}

	code, body = post(`{"from":"` + from + `","to":"` + to + `","wholeRange":true,"queries":[{"type":"traceql","query":"{ kind = client } | count_over_time()","tagFilters":{"server_name":"api"}}]}`)
	if code != http.StatusOK || !strings.Contains(body, `"value":20`) {
		t.Errorf("whole range with the instance filter: %d %s", code, body)
	}
	code, body = post(`{"from":"` + from + `","to":"` + to + `","wholeRange":true,"queries":[{"type":"traceql","query":"{ kind = client } | count_over_time()","tagFilters":{"server_name":"web"}}]}`)
	if code != http.StatusOK || strings.Contains(body, `"value"`) {
		t.Errorf("another instance: %d %s", code, body)
	}
	if code, body := post(`{"from":"` + from + `","to":"` + to + `","queries":[{"type":"traceql","query":"{ }"}]}`); code != http.StatusUnprocessableEntity || !strings.Contains(body, "metrics query") {
		t.Errorf("a search query as a widget: %d %s", code, body)
	}
}

func TestTempoRequestDefaults(t *testing.T) {
	router, project, now := setupTempoAPI(t)
	code, body := tempoGet(t, router, project, "/search", url.Values{"spss": {"00"}, "limit": {"1"}})
	if code != 200 || !strings.Contains(body, "\"spanID\"") {
		t.Fatalf("default spss: %d %s", code, body)
	}
	params := url.Values{"instant": {"true"}, "step": {"invalid"}, "q": {"{} | count_over_time()"}}
	if code, body := tempoGet(t, router, project, "/metrics/query_range", params); code != 200 || !strings.Contains(body, "\"value\":40") {
		t.Fatalf("instant: %d %s", code, body)
	}
	params.Del("instant")
	if code, _ := tempoGet(t, router, project, "/metrics/query_range", params); code != 400 {
		t.Fatalf("range step: %d", code)
	}
	start := now.Add(30 * time.Minute).Format(time.RFC3339)
	if code, _ := tempoGet(t, router, project, "/traces/1", url.Values{"start": {start}}); code != 404 {
		t.Fatalf("default end with clock skew: %d", code)
	}
	if code, _ := tempoGet(t, router, project, "/traces/1", url.Values{"start": {start}, "end": {now.Format(time.RFC3339)}}); code != 400 {
		t.Fatalf("explicit end before start: %d", code)
	}
}

func TestTempoOptionalMessages(t *testing.T) {
	span := &tracepb.Span{Name: "no status"}
	rs := &tracepb.ResourceSpans{ScopeSpans: []*tracepb.ScopeSpans{{Spans: []*tracepb.Span{span}}}}
	data, err := tempoTracesData(&tracequery.Trace{Spans: []*tracequery.Span{{S: span, Context: rs}}})
	if err != nil {
		t.Fatal(err)
	}
	encoded, err := proto.Marshal(data)
	if err != nil {
		t.Fatal(err)
	}
	var decoded tracepb.TracesData
	if err := proto.Unmarshal(encoded, &decoded); err != nil {
		t.Fatal(err)
	}
	resource := decoded.ResourceSpans[0]
	scope := resource.ScopeSpans[0]
	if len(resource.Resource.GetAttributes()) == 0 || scope.Scope == nil || scope.Spans[0].Status == nil || span.Status != nil {
		t.Fatal("Grafana needs resource attributes, scope and status on the wire")
	}
}
