//go:build !transactional_pg && !telemetry_ch && !telemetry_duckdb

package controllers

import (
	"context"
	"database/sql"
	"encoding/json"
	"fmt"
	"math"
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
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/dbtest"
	"github.com/tracewayapp/traceway/backend/v2/app/middleware"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/promquery"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
)

func setupPrometheusAPI(t *testing.T) (*gin.Engine, uuid.UUID, time.Time) {
	t.Helper()
	dbtest.SetupSQLite(t)
	previous := config.Config
	config.Config = &config.Cfg{}
	t.Cleanup(func() { config.Config = previous })
	gin.SetMode(gin.TestMode)
	project, err := db.ExecuteTransaction(func(tx *sql.Tx) (*models.Project, error) {
		p, err := transactional.ProjectRepository.Create(tx, "promql-test", "opentelemetry")
		if err != nil {
			return nil, err
		}
		return p, transactional.MetricRegistryRepository.EnsureRegisteredWithUnits(tx, p.Id, []transactional.MetricRegistrationEntry{
			{Name: "http.server.requests", MetricType: models.MetricTypeCounter, Unit: "1"},
			{Name: "queue.depth", MetricType: models.MetricTypeGauge},
		})
	})
	if err != nil {
		t.Fatal(err)
	}

	// Two hosts count 2 and 3 requests a second, sampled every 10 seconds for
	// 30 minutes; a gauge reads 7 throughout.
	now := time.Now().UTC().Truncate(time.Second)
	var points []models.MetricPoint
	for i := 0; i <= 180; i++ {
		at := now.Add(-30 * time.Minute).Add(time.Duration(i) * 10 * time.Second)
		for host, perSecond := range map[string]float64{"a": 2, "b": 3} {
			points = append(points, models.MetricPoint{ProjectId: project.Id, Name: "http.server.requests", Value: float64(i) * 10 * perSecond, Tags: map[string]string{"host.name": host, "server_name": "api"}, RecordedAt: at})
		}
		points = append(points, models.MetricPoint{ProjectId: project.Id, Name: "queue.depth", Value: 7, Tags: map[string]string{"queue": "mail"}, RecordedAt: at})
	}
	if err := telemetry.MetricPointRepository.InsertAsync(context.Background(), points); err != nil {
		t.Fatal(err)
	}

	withProject := func(c *gin.Context) {
		c.Set(middleware.ProjectIdContextKey, project.Id)
		c.Set(middleware.ProjectContextKey, project)
	}
	router := gin.New()
	api := router.Group("/api/prometheus/:projectId/api/v1", withProject)
	for _, method := range []string{http.MethodGet, http.MethodPost} {
		api.Handle(method, "/query", PrometheusAPIController.Query)
		api.Handle(method, "/query_range", PrometheusAPIController.QueryRange)
		api.Handle(method, "/series", PrometheusAPIController.Series)
		api.Handle(method, "/labels", PrometheusAPIController.Labels)
		api.Handle(method, "/format_query", PrometheusAPIController.FormatQuery)
	}
	api.GET("/label/:name/values", PrometheusAPIController.LabelValues)
	api.GET("/metadata", PrometheusAPIController.Metadata)
	api.GET("/status/buildinfo", PrometheusAPIController.BuildInfo)
	router.POST("/api/metrics/query", withProject, MetricQueryController.Query)
	return router, project.Id, now
}

type promTestResponse struct {
	Status    string          `json:"status"`
	Data      json.RawMessage `json:"data"`
	ErrorType string          `json:"errorType"`
	Error     string          `json:"error"`
	Warnings  []string        `json:"warnings"`
}

func promGet(t *testing.T, router *gin.Engine, projectId uuid.UUID, path string, params url.Values) (int, promTestResponse) {
	t.Helper()
	req := httptest.NewRequest(http.MethodGet, "/api/prometheus/"+projectId.String()+"/api/v1"+path+"?"+params.Encode(), nil)
	return promServe(t, router, req)
}

func promServe(t *testing.T, router *gin.Engine, req *http.Request) (int, promTestResponse) {
	t.Helper()
	w := httptest.NewRecorder()
	router.ServeHTTP(w, req)
	var body promTestResponse
	if err := json.Unmarshal(w.Body.Bytes(), &body); err != nil {
		t.Fatalf("%s: %d %s", req.URL, w.Code, w.Body.String())
	}
	return w.Code, body
}

func promUnix(t time.Time) string {
	return strconv.FormatFloat(float64(t.UnixMilli())/1000, 'f', 3, 64)
}

type promVectorSample struct {
	Metric map[string]string `json:"metric"`
	Value  [2]any            `json:"value"`
}

type promMatrixSeries struct {
	Metric map[string]string `json:"metric"`
	Values [][2]any          `json:"values"`
}

func promValue(t *testing.T, v any) float64 {
	t.Helper()
	f, err := strconv.ParseFloat(v.(string), 64)
	if err != nil {
		t.Fatal(err)
	}
	return f
}

func TestPrometheusInstantQueryRatesACounter(t *testing.T) {
	router, projectId, now := setupPrometheusAPI(t)
	status, body := promGet(t, router, projectId, "/query", url.Values{
		"query": {`sum by (host_name) (rate(http_server_requests{server_name="api"}[5m]))`},
		"time":  {promUnix(now.Add(-time.Minute))},
	})
	if status != http.StatusOK || body.Status != "success" {
		t.Fatalf("%d %+v", status, body)
	}
	var data struct {
		ResultType string             `json:"resultType"`
		Result     []promVectorSample `json:"result"`
	}
	if err := json.Unmarshal(body.Data, &data); err != nil {
		t.Fatal(err)
	}
	if data.ResultType != "vector" || len(data.Result) != 2 {
		t.Fatalf("%s", body.Data)
	}
	for _, s := range data.Result {
		want := map[string]float64{"a": 2, "b": 3}[s.Metric["host_name"]]
		if got := promValue(t, s.Value[1]); math.Abs(got-want) > 0.05*want {
			t.Fatalf("host %s: rate %v, want %v (%s)", s.Metric["host_name"], got, want, body.Data)
		}
	}
}

func TestPrometheusRangeQueryOverAForm(t *testing.T) {
	router, projectId, now := setupPrometheusAPI(t)
	form := url.Values{
		"query": {`{"queue.depth", queue="mail"}`},
		"start": {now.Add(-20 * time.Minute).Format(time.RFC3339)},
		"end":   {now.Add(-10 * time.Minute).Format(time.RFC3339)},
		"step":  {"1m"},
	}
	req := httptest.NewRequest(http.MethodPost, "/api/prometheus/"+projectId.String()+"/api/v1/query_range", strings.NewReader(form.Encode()))
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	status, body := promServe(t, router, req)
	if status != http.StatusOK {
		t.Fatalf("%d %+v", status, body)
	}
	var data struct {
		ResultType string             `json:"resultType"`
		Result     []promMatrixSeries `json:"result"`
	}
	if err := json.Unmarshal(body.Data, &data); err != nil {
		t.Fatal(err)
	}
	if data.ResultType != "matrix" || len(data.Result) != 1 || len(data.Result[0].Values) != 11 || data.Result[0].Metric["__name__"] != "queue.depth" {
		t.Fatalf("%s", body.Data)
	}
	if v := promValue(t, data.Result[0].Values[0][1]); v != 7 {
		t.Fatalf("gauge read %v", v)
	}
}

func TestPrometheusQueryErrors(t *testing.T) {
	router, projectId, now := setupPrometheusAPI(t)
	for _, tc := range []struct {
		path      string
		params    url.Values
		status    int
		errorType string
	}{
		{"/query", url.Values{"query": {"sum("}}, http.StatusBadRequest, "bad_data"},
		{"/query", url.Values{"query": {""}}, http.StatusBadRequest, "bad_data"},
		{"/query_range", url.Values{"query": {"up"}, "start": {promUnix(now)}, "end": {promUnix(now)}, "step": {"0"}}, http.StatusBadRequest, "bad_data"},
		{"/query_range", url.Values{"query": {"up"}, "start": {promUnix(now.Add(-24 * time.Hour))}, "end": {promUnix(now)}, "step": {"1s"}}, http.StatusBadRequest, "bad_data"},
		{"/query", url.Values{"query": {`http_server_requests + on(queue) queue_depth`}, "time": {promUnix(now)}}, http.StatusOK, ""},
		{"/series", url.Values{}, http.StatusBadRequest, "bad_data"},
		{"/query_range", url.Values{"query": {"1"}, "start": {promUnix(now)}, "end": {promUnix(now)}, "step": {"0.0001"}}, http.StatusBadRequest, "bad_data"},
		{"/query", url.Values{"query": {"1"}, "timeout": {"abc"}}, http.StatusBadRequest, "bad_data"},
		{"/query", url.Values{"query": {"1"}, "lookback_delta": {"-1m"}}, http.StatusBadRequest, "bad_data"},
		{"/query", url.Values{"query": {"1"}, "timeout": {"5s"}, "lookback_delta": {"1m"}}, http.StatusOK, ""},
		{"/labels", url.Values{"start": {"0"}}, http.StatusOK, ""},
	} {
		status, body := promGet(t, router, projectId, tc.path, tc.params)
		if status != tc.status || body.ErrorType != tc.errorType {
			t.Fatalf("%s %v: %d %+v", tc.path, tc.params, status, body)
		}
	}
}

func TestPrometheusMetadataEndpoints(t *testing.T) {
	router, projectId, now := setupPrometheusAPI(t)
	window := url.Values{"start": {promUnix(now.Add(-time.Hour))}, "end": {promUnix(now)}}

	_, body := promGet(t, router, projectId, "/label/__name__/values", window)
	if string(body.Data) != `["http.server.requests","queue.depth"]` {
		t.Fatalf("%s", body.Data)
	}
	_, body = promGet(t, router, projectId, "/labels", window)
	if string(body.Data) != `["__name__","host.name","queue","server_name"]` {
		t.Fatalf("%s", body.Data)
	}
	// A UTF-8 label name comes in Prometheus' value encoding.
	_, body = promGet(t, router, projectId, "/label/U__host_2e_name/values", window)
	if string(body.Data) != `["a","b"]` {
		t.Fatalf("%s", body.Data)
	}
	params := url.Values{"match[]": {`http_server_requests{host_name="a"}`}, "start": window["start"], "end": window["end"]}
	_, body = promGet(t, router, projectId, "/series", params)
	if string(body.Data) != `[{"__name__":"http_server_requests","host_name":"a","server_name":"api"}]` {
		t.Fatalf("%s", body.Data)
	}
	_, body = promGet(t, router, projectId, "/metadata", url.Values{})
	var metadata map[string][]prometheusMetadata
	if err := json.Unmarshal(body.Data, &metadata); err != nil || metadata["http.server.requests"][0].Type != "counter" {
		t.Fatalf("%s", body.Data)
	}
	_, body = promGet(t, router, projectId, "/metadata", url.Values{"metric": {"http_server_requests"}})
	if !strings.Contains(string(body.Data), `"http_server_requests":[{"type":"counter"`) {
		t.Fatalf("metadata by the escaped name: %s", body.Data)
	}
	_, body = promGet(t, router, projectId, "/label/host_name/values", window)
	if string(body.Data) != `["a","b"]` {
		t.Fatalf("label values by the escaped name: %s", body.Data)
	}
	_, body = promGet(t, router, projectId, "/query", url.Values{"query": {"queue_depth or http_server_requests"}, "time": {promUnix(now)}, "limit": {"1"}})
	if len(body.Warnings) != 1 || strings.Count(string(body.Data), `"metric"`) != 1 {
		t.Fatalf("limit: %+v %s", body.Warnings, body.Data)
	}
	_, body = promGet(t, router, projectId, "/status/buildinfo", url.Values{})
	if !strings.Contains(string(body.Data), prometheusCompatibleVersion) {
		t.Fatalf("%s", body.Data)
	}
	_, body = promGet(t, router, projectId, "/format_query", url.Values{"query": {"sum(rate(x[5m]))by(a)"}})
	if string(body.Data) != `"sum by (a) (rate(x[5m]))"` {
		t.Fatalf("%s", body.Data)
	}
}

func TestMetricQueryEvaluatesAPromQLSource(t *testing.T) {
	router, _, now := setupPrometheusAPI(t)
	payload := fmt.Sprintf(`{"from":%q,"to":%q,"intervalMinutes":1,"queries":[
		{"type":"promql","query":"sum by (host_name) (rate(http_server_requests[$__rate_interval]))","tagFilters":{"server_name":"api"}},
		{"type":"promql","query":"sum(queue_depth)"}]}`,
		now.Add(-20*time.Minute).Format(time.RFC3339), now.Add(-5*time.Minute).Format(time.RFC3339))
	req := httptest.NewRequest(http.MethodPost, "/api/metrics/query", strings.NewReader(payload))
	w := httptest.NewRecorder()
	router.ServeHTTP(w, req)
	if w.Code != http.StatusOK {
		t.Fatalf("%d %s", w.Code, w.Body.String())
	}
	var resp MetricQueryResponse
	if err := json.Unmarshal(w.Body.Bytes(), &resp); err != nil {
		t.Fatal(err)
	}
	rates := resp.Results[0].Series[`{host_name="b"}`]
	if len(resp.Results) != 2 || len(resp.Results[0].Series) != 2 || len(rates) < 14 || math.Abs(rates[5].Value-3) > 0.15 {
		t.Fatalf("%s", w.Body.String())
	}
	if total := resp.Results[1].Series["__all__"]; len(total) == 0 || total[0].Value != 7 {
		t.Fatalf("%s", w.Body.String())
	}

	for query, want := range map[string]string{
		"sum(":                         "PromQL: ",
		"":                             "a PromQL source needs a query",
		`{"http.server.requests"}[5m]`: "range vector",
		`"text"`:                       "PromQL: the query returns a string",
	} {
		body := fmt.Sprintf(`{"from":%q,"to":%q,"queries":[{"type":"promql","query":%q}]}`, now.Add(-time.Hour).Format(time.RFC3339), now.Format(time.RFC3339), query)
		w := httptest.NewRecorder()
		router.ServeHTTP(w, httptest.NewRequest(http.MethodPost, "/api/metrics/query", strings.NewReader(body)))
		if w.Code != http.StatusUnprocessableEntity || !strings.Contains(w.Body.String(), want) {
			t.Fatalf("%q: %d %s", query, w.Code, w.Body.String())
		}
	}
}

func TestWidgetValidationKeepsPromQLOutOfBucketWidgets(t *testing.T) {
	promqlSource := json.RawMessage(`{"sources":[{"type":"promql","query":"sum(up)"}]}`)
	if msg := validateWidgetConfig("line_chart", promqlSource); msg != "" {
		t.Fatal(msg)
	}
	for _, widgetType := range []string{"rating_bar", "breakdown_table"} {
		if msg := validateWidgetConfig(widgetType, promqlSource); !strings.Contains(msg, "metric sources only") {
			t.Fatalf("%s: %q", widgetType, msg)
		}
	}
}

func metricQuery(t *testing.T, router *gin.Engine, payload string) (int, MetricQueryResponse, string) {
	t.Helper()
	w := httptest.NewRecorder()
	router.ServeHTTP(w, httptest.NewRequest(http.MethodPost, "/api/metrics/query", strings.NewReader(payload)))
	var resp MetricQueryResponse
	_ = json.Unmarshal(w.Body.Bytes(), &resp)
	return w.Code, resp, w.Body.String()
}

func TestAPromQLSourceLeavesOutValuesJSONCannotHold(t *testing.T) {
	router, projectId, now := setupPrometheusAPI(t)
	for _, wholeRange := range []bool{false, true} {
		payload := fmt.Sprintf(`{"from":%q,"to":%q,"intervalMinutes":1,"wholeRange":%t,"queries":[
			{"type":"promql","query":"vector(0/0)"},{"type":"promql","query":"1/0"},{"type":"promql","query":"sum(queue_depth) / 0 or vector(2)"}]}`,
			now.Add(-10*time.Minute).Format(time.RFC3339), now.Format(time.RFC3339), wholeRange)
		code, resp, body := metricQuery(t, router, payload)
		if code != http.StatusOK || len(resp.Results) != 3 || len(resp.Results[0].Series) != 0 || len(resp.Results[1].Series) != 0 {
			t.Fatalf("wholeRange %t: %d %s", wholeRange, code, body)
		}
	}
	// The Prometheus API writes values as strings, which hold NaN as Prometheus does.
	_, body := promGet(t, router, projectId, "/query", url.Values{"query": {"vector(0/0)"}, "time": {promUnix(now)}})
	if body.Status != "success" || !strings.Contains(string(body.Data), `"NaN"`) {
		t.Fatalf("%+v %s", body, body.Data)
	}
}

func TestADashboardQueryMayExpandPastTheQueryLengthLimit(t *testing.T) {
	router, _, now := setupPrometheusAPI(t)
	query := "vector(1)" + strings.Repeat(" + 0*rate(queue_depth[$__range])", (16<<10-20)/len(" + 0*rate(queue_depth[$__range])"))
	payload := fmt.Sprintf(`{"from":%q,"to":%q,"wholeRange":true,"queries":[{"type":"promql","query":%q}]}`,
		now.Add(-(400*24*time.Hour + time.Hour + time.Minute + time.Second)).Format(time.RFC3339), now.Format(time.RFC3339), query)
	if code, resp, body := metricQuery(t, router, payload); code != http.StatusOK || len(resp.Results) != 1 {
		t.Fatalf("%d %s", code, body)
	}
}

func TestPrometheusMetadataPrefersTheExactName(t *testing.T) {
	router, projectId, _ := setupPrometheusAPI(t)
	_, err := db.ExecuteTransaction(func(tx *sql.Tx) (struct{}, error) {
		return struct{}{}, transactional.MetricRegistryRepository.EnsureRegisteredWithUnits(tx, projectId, []transactional.MetricRegistrationEntry{
			{Name: "a.b", MetricType: models.MetricTypeGauge, Unit: "dot"},
			{Name: "a_b", MetricType: models.MetricTypeCounter, Unit: "underscore"},
		})
	})
	if err != nil {
		t.Fatal(err)
	}
	for _, limit := range []string{"", "1"} {
		_, body := promGet(t, router, projectId, "/metadata", url.Values{"metric": {"a_b"}, "limit": {limit}})
		if string(body.Data) != `{"a_b":[{"type":"counter","help":"","unit":"underscore"}]}` {
			t.Fatalf("limit %q: %s", limit, body.Data)
		}
	}
}

func TestPrometheusRequestsEndWithTheClient(t *testing.T) {
	router, projectId, now := setupPrometheusAPI(t)
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	req := httptest.NewRequest(http.MethodGet, "/api/prometheus/"+projectId.String()+"/api/v1/query?"+url.Values{"query": {"queue_depth"}, "time": {promUnix(now)}}.Encode(), nil).WithContext(ctx)
	if code, body := promServe(t, router, req); code != statusClientClosedRequest || body.ErrorType != "canceled" {
		t.Fatalf("%d %+v", code, body)
	}
	if _, err := promquery.LoadRegistry(ctx, projectId); err == nil {
		t.Fatal("a registry read must end with its context")
	}
}

func TestPrometheusSeriesBoundsItsSelectors(t *testing.T) {
	router, projectId, _ := setupPrometheusAPI(t)
	params := url.Values{}
	for range 101 {
		params.Add("match[]", "queue_depth")
	}
	if code, body := promGet(t, router, projectId, "/series", params); code != http.StatusBadRequest || !strings.Contains(body.Error, "at most 100") {
		t.Fatalf("%d %+v", code, body)
	}
}
