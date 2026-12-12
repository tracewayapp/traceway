//go:build !transactional_pg && !telemetry_ch && !telemetry_duckdb

package controllers

import (
	"context"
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
)

func setupLokiAPI(t *testing.T) (*gin.Engine, uuid.UUID, time.Time) {
	t.Helper()
	dbtest.SetupSQLite(t)
	previous := config.Config
	config.Config = &config.Cfg{}
	t.Cleanup(func() { config.Config = previous })
	gin.SetMode(gin.TestMode)
	projectId := uuid.New()

	// Over the last 30 minutes the api logs a line every 10 seconds, every sixth
	// one an error, and the worker a line a minute.
	now := time.Now().UTC().Truncate(time.Minute)
	var records []models.LogRecord
	for i := 0; i < 180; i++ {
		at := now.Add(-30 * time.Minute).Add(time.Duration(i) * 10 * time.Second)
		severity, text, body := uint8(9), "INFO", fmt.Sprintf(`{"status":200,"took":"%dms"}`, i%7+1)
		if i%6 == 0 {
			severity, text, body = 17, "ERROR", `{"status":500,"took":"9ms","error":"upstream timed out"}`
		}
		records = append(records, models.LogRecord{Id: uuid.New(), ProjectId: projectId, Timestamp: at, ServiceName: "api",
			SeverityNumber: severity, SeverityText: text, Body: body, TraceId: fmt.Sprintf("%032x", i),
			ResourceAttributes: map[string]string{"service.name": "api", "k8s.namespace.name": "prod"},
			LogAttributes:      map[string]string{"http.route": "/orders"}})
		if i%6 == 3 {
			records = append(records, models.LogRecord{Id: uuid.New(), ProjectId: projectId, Timestamp: at, ServiceName: "worker",
				SeverityNumber: 9, Body: "job=sync status=done"})
		}
	}
	if err := telemetry.LogRecordRepository.InsertAsync(context.Background(), records); err != nil {
		t.Fatal(err)
	}

	withProject := func(c *gin.Context) { c.Set(middleware.ProjectIdContextKey, projectId) }
	router := gin.New()
	api := router.Group("/api/loki/:projectId/loki/api/v1", middleware.LokiErrors, func(c *gin.Context) {
		if c.GetHeader("Authorization") == "Bearer wrong" {
			c.AbortWithStatusJSON(http.StatusForbidden, gin.H{"error": "Access denied"})
		}
	}, withProject)
	for _, method := range []string{http.MethodGet, http.MethodPost} {
		api.Handle(method, "/query", LokiAPIController.Query)
		api.Handle(method, "/query_range", LokiAPIController.QueryRange)
		api.Handle(method, "/series", LokiAPIController.Series)
		api.Handle(method, "/labels", LokiAPIController.Labels)
		api.Handle(method, "/index/stats", LokiAPIController.IndexStats)
	}
	api.GET("/label/:name/values", LokiAPIController.LabelValues)
	api.GET("/detected_fields", LokiAPIController.DetectedFields)
	api.GET("/status/buildinfo", LokiAPIController.BuildInfo)
	router.POST("/api/metrics/query", withProject, MetricQueryController.Query)
	return router, projectId, now
}

func lokiGet(t *testing.T, router *gin.Engine, projectId uuid.UUID, path string, params url.Values, header ...string) (int, string) {
	t.Helper()
	req := httptest.NewRequest(http.MethodGet, "/api/loki/"+projectId.String()+"/loki/api/v1"+path+"?"+params.Encode(), nil)
	for i := 0; i+1 < len(header); i += 2 {
		req.Header.Set(header[i], header[i+1])
	}
	w := httptest.NewRecorder()
	router.ServeHTTP(w, req)
	return w.Code, w.Body.String()
}

type lokiTestResponse struct {
	Status string `json:"status"`
	Data   struct {
		ResultType    string          `json:"resultType"`
		Result        json.RawMessage `json:"result"`
		EncodingFlags []string        `json:"encodingFlags"`
		Stats         struct {
			Summary struct {
				TotalLinesProcessed int64 `json:"totalLinesProcessed"`
			} `json:"summary"`
		} `json:"stats"`
	} `json:"data"`
}

func decodeLoki(t *testing.T, status int, body string, into any) {
	t.Helper()
	if status != http.StatusOK {
		t.Fatalf("%d %s", status, body)
	}
	if err := json.Unmarshal([]byte(body), into); err != nil {
		t.Fatalf("%v: %s", err, body)
	}
}

func TestLokiQueryRangeReturnsStreams(t *testing.T) {
	router, projectId, now := setupLokiAPI(t)
	params := url.Values{
		"query":     {`{service_name="api"} | json | status >= 500`},
		"start":     {strconv.FormatInt(now.Add(-time.Hour).UnixNano(), 10)},
		"end":       {strconv.FormatInt(now.UnixNano(), 10)},
		"limit":     {"3"},
		"direction": {"backward"},
	}

	var categorized lokiTestResponse
	status, body := lokiGet(t, router, projectId, "/query_range", params, "X-Loki-Response-Encoding-Flags", "categorize-labels")
	decodeLoki(t, status, body, &categorized)
	var streams []struct {
		Stream map[string]string `json:"stream"`
		Values [][]any           `json:"values"`
	}
	if err := json.Unmarshal(categorized.Data.Result, &streams); err != nil {
		t.Fatal(err)
	}
	if categorized.Data.ResultType != "streams" || len(categorized.Data.EncodingFlags) != 1 || len(streams) != 1 {
		t.Fatalf("%s", body)
	}
	if fmt.Sprint(streams[0].Stream) != "map[k8s_namespace_name:prod service_name:api]" || len(streams[0].Values) != 3 {
		t.Fatalf("stream %v with %d values", streams[0].Stream, len(streams[0].Values))
	}
	first := streams[0].Values[0]
	if first[0] != strconv.FormatInt(now.Add(-30*time.Minute+174*10*time.Second).UnixNano(), 10) {
		t.Fatalf("newest line at %v", first[0])
	}
	labels := first[2].(map[string]any)
	if labels["structuredMetadata"].(map[string]any)["detected_level"] != "error" || labels["parsed"].(map[string]any)["error"] != "upstream timed out" {
		t.Fatalf("line labels %v", labels)
	}

	var merged lokiTestResponse
	status, body = lokiGet(t, router, projectId, "/query_range", params)
	decodeLoki(t, status, body, &merged)
	if err := json.Unmarshal(merged.Data.Result, &streams); err != nil {
		t.Fatal(err)
	}
	if merged.Data.EncodingFlags != nil || len(streams) != 3 || streams[0].Stream["detected_level"] != "error" || streams[0].Stream["status"] != "500" || len(streams[0].Values[0]) != 2 {
		t.Fatalf("%s", body)
	}
}

func TestLokiMetricQueries(t *testing.T) {
	router, projectId, now := setupLokiAPI(t)
	var res lokiTestResponse
	status, body := lokiGet(t, router, projectId, "/query_range", url.Values{
		"query": {`sum by (detected_level) (count_over_time({service_name=~"api|worker"} [5m]))`},
		"start": {now.Add(-10 * time.Minute).Format(time.RFC3339)},
		"end":   {now.Format(time.RFC3339)},
		"step":  {"300"},
	})
	decodeLoki(t, status, body, &res)
	var matrix []struct {
		Metric map[string]string `json:"metric"`
		Values [][2]any          `json:"values"`
	}
	if err := json.Unmarshal(res.Data.Result, &matrix); err != nil {
		t.Fatal(err)
	}
	// Each five minutes hold 30 api lines, 5 of them errors, and 5 worker lines.
	if res.Data.ResultType != "matrix" || len(matrix) != 2 || matrix[0].Metric["detected_level"] != "error" || matrix[1].Metric["detected_level"] != "info" {
		t.Fatalf("%s", body)
	}
	for _, v := range matrix[1].Values {
		if v[1] != "30" {
			t.Fatalf("info counts %v", matrix[1].Values)
		}
	}
	if res.Data.Stats.Summary.TotalLinesProcessed == 0 {
		t.Fatalf("no stats: %s", body)
	}

	status, body = lokiGet(t, router, projectId, "/query", url.Values{"query": {"vector(1)+vector(1)"}, "time": {strconv.FormatInt(now.Unix(), 10)}})
	decodeLoki(t, status, body, &res)
	if res.Data.ResultType != "vector" || !strings.Contains(string(res.Data.Result), `"2"`) {
		t.Fatalf("%s", body)
	}

	status, body = lokiGet(t, router, projectId, "/query", url.Values{"query": {`sum(rate({service_name="api"} |= "timed out" [10m]))`}, "time": {strconv.FormatInt(now.UnixNano(), 10)}})
	decodeLoki(t, status, body, &res)
	if !strings.Contains(string(res.Data.Result), `"0.015"`) {
		t.Fatalf("%s", body)
	}
}

func TestLokiErrorsArePlainText(t *testing.T) {
	router, projectId, now := setupLokiAPI(t)
	for _, tc := range []struct {
		path   string
		params url.Values
		header []string
		status int
		want   string
	}{
		{"/query", url.Values{"query": {`{service_name="api"}`}}, nil, http.StatusBadRequest, "log queries are not supported as an instant query type"},
		{"/query_range", url.Values{"query": {`{service_name="api"`}}, nil, http.StatusBadRequest, "parse error"},
		{"/query_range", url.Values{"query": {`{service_name="api"}`}, "limit": {"9000"}}, nil, http.StatusBadRequest, "max_entries_limit_per_query"},
		{"/query_range", url.Values{"query": {`count_over_time({service_name="api"}[1m])`}, "start": {"0"}, "end": {strconv.FormatInt(now.Unix(), 10)}}, nil, http.StatusBadRequest, "exceeds the limit"},
		{"/query_range", url.Values{"query": {`sum(count_over_time({service_name="api"} | json | unwrap took [1m]))`}}, nil, http.StatusBadRequest, "cannot take an unwrapped value"},
		{"/query_range", url.Values{"query": {`{service_name="api"}`}}, []string{"Authorization", "Bearer wrong"}, http.StatusForbidden, "Access denied"},
	} {
		status, body := lokiGet(t, router, projectId, tc.path, tc.params, tc.header...)
		if status != tc.status || !strings.Contains(body, tc.want) || strings.HasPrefix(body, "{") {
			t.Errorf("%s %v: %d %q", tc.path, tc.params, status, body)
		}
	}
}

func TestLokiLabelEndpoints(t *testing.T) {
	router, projectId, now := setupLokiAPI(t)
	start := strconv.FormatInt(now.Add(-time.Hour).UnixNano(), 10)
	var names struct {
		Data []string `json:"data"`
	}
	status, body := lokiGet(t, router, projectId, "/labels", url.Values{"start": {start}})
	decodeLoki(t, status, body, &names)
	if strings.Join(names.Data, ",") != "detected_level,k8s_namespace_name,service_name" {
		t.Fatalf("%s", body)
	}
	status, body = lokiGet(t, router, projectId, "/label/service_name/values", url.Values{"start": {start}})
	decodeLoki(t, status, body, &names)
	if strings.Join(names.Data, ",") != "api,worker" {
		t.Fatalf("%s", body)
	}
	status, body = lokiGet(t, router, projectId, "/label/detected_level/values", url.Values{"start": {start}, "query": {`{service_name="worker"}`}})
	decodeLoki(t, status, body, &names)
	if strings.Join(names.Data, ",") != "info" {
		t.Fatalf("%s", body)
	}

	var series struct {
		Data []map[string]string `json:"data"`
	}
	status, body = lokiGet(t, router, projectId, "/series", url.Values{"start": {start}, "match[]": {`{service_name=~".+"}`}})
	decodeLoki(t, status, body, &series)
	if len(series.Data) != 2 {
		t.Fatalf("%s", body)
	}

	var stats struct{ Streams, Entries, Bytes int64 }
	status, body = lokiGet(t, router, projectId, "/index/stats", url.Values{"start": {start}, "query": {`{service_name="worker"}`}})
	decodeLoki(t, status, body, &stats)
	if stats.Streams != 1 || stats.Entries != 30 || stats.Bytes != 30*int64(len("job=sync status=done")) {
		t.Fatalf("%s", body)
	}

	var fields struct {
		Fields []struct{ Label, Type string } `json:"fields"`
	}
	status, body = lokiGet(t, router, projectId, "/detected_fields", url.Values{"start": {start}, "query": {`{service_name="api"}`}})
	decodeLoki(t, status, body, &fields)
	if !strings.Contains(body, `"label":"http_route"`) {
		t.Fatalf("%s", body)
	}

	var build struct{ Version string }
	status, body = lokiGet(t, router, projectId, "/status/buildinfo", nil)
	decodeLoki(t, status, body, &build)
	if build.Version == "" {
		t.Fatalf("%s", body)
	}
}

func TestParseLokiTime(t *testing.T) {
	if got, err := parseLokiTime("1772359200.000000001", time.Time{}); err != nil || got.Nanosecond() != 1 {
		t.Errorf("fractional timestamp: %s %v", got, err)
	}
	if _, err := parseLokiTime("3000-01-01T00:00:00Z", time.Time{}); err == nil {
		t.Error("accepted a timestamp outside int64 nanoseconds")
	}
	want := time.Date(2026, 3, 1, 10, 0, 0, 500_000_000, time.UTC)
	for _, value := range []string{"1772359200500000000", "1772359200.5", "2026-03-01T10:00:00.5Z"} {
		got, err := parseLokiTime(value, time.Time{})
		if err != nil || !got.Equal(want) {
			t.Errorf("%s: %s %v", value, got, err)
		}
	}
	if got, _ := parseLokiTime("1772359200", time.Time{}); !got.Equal(want.Truncate(time.Second)) {
		t.Errorf("seconds: %s", got)
	}
}

func TestLogQLWidgetSource(t *testing.T) {
	router, projectId, now := setupLokiAPI(t)
	post := func(body map[string]any) (int, string) {
		t.Helper()
		raw, _ := json.Marshal(body)
		req := httptest.NewRequest(http.MethodPost, "/api/metrics/query?projectId="+projectId.String(), strings.NewReader(string(raw)))
		req.Header.Set("Content-Type", "application/json")
		w := httptest.NewRecorder()
		router.ServeHTTP(w, req)
		return w.Code, w.Body.String()
	}
	query := map[string]any{
		"type":       "logql",
		"query":      `sum by (detected_level) (count_over_time({k8s_namespace_name="prod"}[$__auto]))`,
		"tagFilters": map[string]string{"server_name": "api"},
	}
	status, body := post(map[string]any{"queries": []any{query}, "from": now.Add(-30 * time.Minute), "to": now, "intervalMinutes": 10})
	var res MetricQueryResponse
	decodeLoki(t, status, body, &res)
	errors, infos := res.Results[0].Series[`{detected_level="error"}`], res.Results[0].Series[`{detected_level="info"}`]
	if res.Results[0].Name != query["query"] || len(errors) == 0 || len(infos) == 0 {
		t.Fatalf("%s", body)
	}
	// Errors fall on minute boundaries, from now-30m through now-1m.
	// The last (now-10m, now] window excludes the one exactly at now-10m.
	if last := errors[len(errors)-1]; last.Value != 9 || !last.Timestamp.Equal(truncateUnix(now, 10*time.Minute)) {
		t.Fatalf("errors %v", errors)
	}

	// The error exactly at now-30m is outside the open left edge.
	status, body = post(map[string]any{"queries": []any{query}, "from": now.Add(-30 * time.Minute), "to": now, "wholeRange": true})
	decodeLoki(t, status, body, &res)
	if v := res.Results[0].Series[`{detected_level="error"}`]; len(v) != 1 || v[0].Value != 29 {
		t.Fatalf("whole range: %s", body)
	}

	status, body = post(map[string]any{"queries": []any{query}, "from": now.Add(-60400 * time.Millisecond), "to": now, "wholeRange": true})
	decodeLoki(t, status, body, &res)
	if v := res.Results[0].Series[`{detected_level="error"}`]; len(v) != 1 || v[0].Value != 1 {
		t.Fatalf("fractional range lost the error one minute ago: %s", body)
	}

	to := now.Add(-time.Second)
	status, body = post(map[string]any{"queries": []any{query, map[string]string{"type": "promql", "query": "vector(10)"}}, "from": to.Add(-5 * time.Minute), "to": to, "intervalMinutes": 1})
	decodeLoki(t, status, body, &res)
	logs := res.Results[0].Series[`{detected_level="info"}`]
	metrics := res.Results[1].Series["__all__"]
	if len(logs) == 0 || len(metrics) == 0 || !logs[len(logs)-1].Timestamp.Equal(metrics[len(metrics)-1].Timestamp) || logs[len(logs)-1].Value != 5 {
		t.Fatalf("mixed widget lost the latest logs or split the stack: %s", body)
	}

	query["query"] = `{service_name="api"}`
	status, body = post(map[string]any{"queries": []any{query}, "from": now.Add(-30 * time.Minute), "to": now, "intervalMinutes": 10})
	if status != http.StatusUnprocessableEntity || !strings.Contains(body, "must be a metric query") {
		t.Fatalf("%d %s", status, body)
	}
	if msg := validateWidgetConfig("line_chart", json.RawMessage(`{"sources":[{"type":"logql","query":"sum(rate({service_name=\"api\"} |= \"x\" [$__interval]))"}]}`)); msg != "" {
		t.Fatalf("a LogQL source was refused: %s", msg)
	}
	if msg := validateWidgetConfig("rating_bar", json.RawMessage(`{"sources":[{"type":"logql","query":"sum(rate({service_name=\"api\"}[5m]))"}]}`)); msg == "" {
		t.Fatal("a rating bar took a LogQL source")
	}
}

// Grafana reads a Loki response as a stream: it picks its parser from the
// encodingFlags it has seen before the result, and a categorized line must carry
// its third element even when it has no labels in it. Grafana 12 failed to read
// the logs when either was missing.
func TestLokiCategorizedStreamsReadAsGrafanaReadsThem(t *testing.T) {
	router, projectId, now := setupLokiAPI(t)
	status, body := lokiGet(t, router, projectId, "/query_range", url.Values{
		"query": {`{service_name="worker"} | keep service_name`},
		"start": {strconv.FormatInt(now.Add(-time.Hour).UnixNano(), 10)},
		"limit": {"2"},
	}, "X-Loki-Response-Encoding-Flags", "categorize-labels")
	if status != http.StatusOK {
		t.Fatalf("%d %s", status, body)
	}
	if flags, result := strings.Index(body, `"encodingFlags"`), strings.Index(body, `"result"`); flags < 0 || flags > result {
		t.Fatalf("encodingFlags must come before result: %s", body)
	}
	var res struct {
		Data struct {
			Result []struct {
				Values [][]json.RawMessage `json:"values"`
			} `json:"result"`
		} `json:"data"`
	}
	if err := json.Unmarshal([]byte(body), &res); err != nil {
		t.Fatal(err)
	}
	for _, v := range res.Data.Result[0].Values {
		if len(v) != 3 || string(v[2]) != "{}" {
			t.Fatalf("a line without labels must still have {} as its third element: %s", body)
		}
	}
}

func TestLokiIntervalAndMetadata(t *testing.T) {
	router, id, end := setupLokiAPI(t)
	params := url.Values{"since": {"4m"}, "end": {end.Format(time.RFC3339)}, "query": {`{service_name="api"}`}, "interval": {"1m"}, "limit": {"3"}, "direction": {"forward"}}
	status, body := lokiGet(t, router, id, "/query_range", params, "X-Loki-Response-Encoding-Flags", "categorize-labels")
	var result struct {
		Data struct{ Result []struct{ Values [][]any } }
	}
	decodeLoki(t, status, body, &result)
	if len(result.Data.Result) != 1 || len(result.Data.Result[0].Values) != 3 {
		t.Fatal(body)
	}
	for i, v := range result.Data.Result[0].Values {
		if v[0] != strconv.FormatInt(end.Add(time.Duration(i-4)*time.Minute).UnixNano(), 10) {
			t.Fatalf("interval: %v", v)
		}
	}
	params.Add("query", `{service_name=~"api|worker"}`)
	status, body = lokiGet(t, router, id, "/index/stats", params)
	var stats struct{ Entries int }
	decodeLoki(t, status, body, &stats)
	if stats.Entries != 28 {
		t.Fatalf("overlapping selectors: %s", body)
	}
	params.Set("query", `{service_name="api"}`)
	status, body = lokiGet(t, router, id, "/detected_fields", params)
	if status != 200 || !strings.Contains(body, `"label":"status"`) || !strings.Contains(body, `"label":"took"`) {
		t.Fatal(body)
	}
	params.Set("query", `{service_name="api"} |= "ignored"`)
	if status, _ := lokiGet(t, router, id, "/labels", params); status != 400 {
		t.Fatalf("selector with pipeline: %d", status)
	}
	params.Set("query", `vector(1)`)
	params.Set("since", "12s")
	params.Set("step", "0.0015")
	if status, _ := lokiGet(t, router, id, "/query_range", params); status != 400 {
		t.Fatalf("point limit: %d", status)
	}
}
