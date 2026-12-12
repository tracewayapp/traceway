package controllers

import (
	"context"
	"errors"
	"fmt"
	"math"
	"net/http"
	"runtime"
	"sort"
	"strconv"
	"strings"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/google/uuid"
	"github.com/prometheus/common/model"
	"github.com/prometheus/prometheus/model/labels"
	"github.com/prometheus/prometheus/promql"
	"github.com/prometheus/prometheus/promql/parser"
	"github.com/tracewayapp/traceway/backend/v2/app/middleware"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/promquery"
	"github.com/tracewayapp/traceway/backend/v2/app/traceway"
)

// prometheusAPIController serves the read side of the Prometheus HTTP API
// (https://prometheus.io/docs/prometheus/latest/querying/api/) over one project's
// metrics, so Grafana and other PromQL clients can use Traceway as a Prometheus
// data source at /api/prometheus/<projectId>.
type prometheusAPIController struct{}

var PrometheusAPIController = prometheusAPIController{}

// prometheusCompatibleVersion is the Prometheus release whose engine evaluates the
// queries. Grafana reads it from buildinfo to decide which features to offer.
const prometheusCompatibleVersion = "3.16.0"

// The default range of the metadata endpoints when a client sends none.
const prometheusDefaultMetadataRange = 24 * time.Hour

type prometheusResponse struct {
	Status    string   `json:"status"`
	Data      any      `json:"data,omitempty"`
	ErrorType string   `json:"errorType,omitempty"`
	Error     string   `json:"error,omitempty"`
	Warnings  []string `json:"warnings,omitempty"`
	Infos     []string `json:"infos,omitempty"`
}

type prometheusQueryData struct {
	ResultType parser.ValueType `json:"resultType"`
	Result     any              `json:"result"`
}

func prometheusSuccess(c *gin.Context, data any, warnings, infos []string) {
	c.JSON(http.StatusOK, prometheusResponse{Status: "success", Data: data, Warnings: warnings, Infos: infos})
}

func prometheusFail(c *gin.Context, errorType promquery.ErrorType, err error) {
	status := http.StatusUnprocessableEntity
	switch errorType {
	case promquery.ErrorBadData:
		status = http.StatusBadRequest
	case promquery.ErrorTimeout:
		status = http.StatusServiceUnavailable
	case promquery.ErrorCanceled:
		status = statusClientClosedRequest
	case promquery.ErrorInternal:
		status = http.StatusInternalServerError
		_ = c.Error(traceway.NewStackTraceErrorf("prometheus API: %w", err))
		err = errors.New("the metrics could not be read")
	}
	c.JSON(status, prometheusResponse{Status: "error", ErrorType: string(errorType), Error: err.Error()})
}

func prometheusFailWith(c *gin.Context, err error) {
	var perr *promquery.Error
	if errors.As(err, &perr) {
		prometheusFail(c, perr.Type, perr.Err)
		return
	}
	prometheusFail(c, promquery.ErrorInternal, err)
}

func prometheusBadData(c *gin.Context, format string, args ...any) {
	prometheusFail(c, promquery.ErrorBadData, fmt.Errorf(format, args...))
}

// prometheusForm reads the parameters from the URL and, for a POST, from the
// url-encoded body, as Prometheus does.
func prometheusForm(c *gin.Context) bool {
	if err := c.Request.ParseForm(); err != nil {
		var tooLarge *http.MaxBytesError
		if errors.As(err, &tooLarge) {
			c.JSON(http.StatusRequestEntityTooLarge, prometheusResponse{Status: "error", ErrorType: string(promquery.ErrorBadData), Error: "the request body is too large"})
			return false
		}
		prometheusBadData(c, "invalid parameters: %v", err)
		return false
	}
	return true
}

func prometheusProject(c *gin.Context) (uuid.UUID, bool) {
	projectId, err := middleware.GetProjectId(c)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("RequireProjectAccess middleware must be applied: %w", err))
		return uuid.Nil, false
	}
	return projectId, true
}

func parsePrometheusTime(value string, fallback time.Time) (time.Time, error) {
	if value == "" {
		return fallback, nil
	}
	if f, err := strconv.ParseFloat(value, 64); err == nil {
		if math.IsNaN(f) || math.IsInf(f, 0) {
			return time.Time{}, fmt.Errorf("cannot parse %q to a valid timestamp", value)
		}
		sec, frac := math.Modf(f)
		return time.Unix(int64(sec), int64(math.Round(frac*1e3))*int64(time.Millisecond)).UTC(), nil
	}
	if t, err := time.Parse(time.RFC3339Nano, value); err == nil {
		return t.UTC(), nil
	}
	return time.Time{}, fmt.Errorf("cannot parse %q to a valid timestamp", value)
}

func parsePrometheusDuration(value string) (time.Duration, error) {
	if f, err := strconv.ParseFloat(value, 64); err == nil {
		d := f * float64(time.Second)
		if math.IsNaN(d) || d >= float64(math.MaxInt64) || d <= float64(math.MinInt64) {
			return 0, fmt.Errorf("cannot parse %q to a valid duration: it overflows int64", value)
		}
		return time.Duration(d), nil
	}
	if d, err := model.ParseDuration(value); err == nil {
		return time.Duration(d), nil
	}
	return 0, fmt.Errorf("cannot parse %q to a valid duration", value)
}

func (c *prometheusAPIController) Query(ctx *gin.Context) {
	projectId, ok := prometheusProject(ctx)
	if !ok || !prometheusForm(ctx) {
		return
	}
	form := ctx.Request.Form
	ts, err := parsePrometheusTime(form.Get("time"), time.Now().UTC())
	if err != nil {
		prometheusBadData(ctx, "invalid parameter \"time\": %v", err)
		return
	}
	c.run(ctx, promquery.Request{ProjectId: projectId, Query: form.Get("query"), Start: ts, End: ts})
}

// queryOptions reads the optional parameters both query endpoints take:
// lookback_delta, and the timeout, which can only shorten the 30 second limit.
// The context it returns ends with the request too, so a client that goes away
// stops its query.
func queryOptions(ctx *gin.Context, req *promquery.Request) (context.Context, context.CancelFunc, bool) {
	form := ctx.Request.Form
	if raw := form.Get("lookback_delta"); raw != "" {
		d, err := parsePrometheusDuration(raw)
		if err != nil || d < 0 {
			prometheusBadData(ctx, "invalid parameter \"lookback_delta\": %v", orNegative(err))
			return nil, nil, false
		}
		req.LookbackDelta = d
	}
	if raw := form.Get("timeout"); raw != "" {
		d, err := parsePrometheusDuration(raw)
		if err != nil || d <= 0 {
			prometheusBadData(ctx, "invalid parameter \"timeout\": %v", orNegative(err))
			return nil, nil, false
		}
		qctx, cancel := context.WithTimeout(ctx.Request.Context(), min(d, promquery.QueryTimeout))
		return qctx, cancel, true
	}
	qctx, cancel := context.WithTimeout(ctx.Request.Context(), promquery.QueryTimeout)
	return qctx, cancel, true
}

// registryFailed answers a failed registry read: as the query's timeout or
// cancellation when its context ended, else as an internal error.
func registryFailed(c *gin.Context, ctx context.Context, err error) {
	switch {
	case errors.Is(ctx.Err(), context.DeadlineExceeded):
		prometheusFail(c, promquery.ErrorTimeout, fmt.Errorf("the query timed out after %s; shorten the range or add label matchers", promquery.QueryTimeout))
	case ctx.Err() != nil:
		prometheusFail(c, promquery.ErrorCanceled, errors.New("the request was canceled"))
	default:
		prometheusFail(c, promquery.ErrorInternal, fmt.Errorf("failed to load the metric registry: %w", err))
	}
}

func orNegative(err error) error {
	if err == nil {
		return errors.New("must be positive")
	}
	return err
}

func (c *prometheusAPIController) QueryRange(ctx *gin.Context) {
	projectId, ok := prometheusProject(ctx)
	if !ok || !prometheusForm(ctx) {
		return
	}
	form := ctx.Request.Form
	start, err := parsePrometheusTime(form.Get("start"), time.Time{})
	if err != nil || form.Get("start") == "" {
		prometheusBadData(ctx, "invalid parameter \"start\": %v", orMissing(err))
		return
	}
	end, err := parsePrometheusTime(form.Get("end"), time.Time{})
	if err != nil || form.Get("end") == "" {
		prometheusBadData(ctx, "invalid parameter \"end\": %v", orMissing(err))
		return
	}
	if end.Before(start) {
		prometheusBadData(ctx, "end timestamp must not be before start time")
		return
	}
	if end.Sub(start) > metricQueryMaxRange {
		prometheusBadData(ctx, "the time range must be at most %d days", int(metricQueryMaxRange.Hours()/24))
		return
	}
	step, err := parsePrometheusDuration(form.Get("step"))
	if err != nil {
		prometheusBadData(ctx, "invalid parameter \"step\": %v", err)
		return
	}
	if step <= 0 {
		prometheusBadData(ctx, "zero or negative query resolution step widths are not accepted. Try a positive integer")
		return
	}
	if step < time.Millisecond {
		prometheusBadData(ctx, "the query resolution step must be at least 1ms")
		return
	}
	if end.Sub(start)/step > promquery.MaxPointsPerSeries {
		prometheusBadData(ctx, "exceeded maximum resolution of %d points per timeseries. Try decreasing the query resolution (?step=XX)", promquery.MaxPointsPerSeries)
		return
	}
	c.run(ctx, promquery.Request{ProjectId: projectId, Query: form.Get("query"), Start: start, End: end, Step: step})
}

func orMissing(err error) error {
	if err == nil {
		return errors.New("missing")
	}
	return err
}

func (c *prometheusAPIController) run(ctx *gin.Context, req promquery.Request) {
	if strings.TrimSpace(req.Query) == "" {
		prometheusBadData(ctx, "invalid parameter \"query\": empty query")
		return
	}
	limit, ok := prometheusLimit(ctx)
	if !ok {
		return
	}
	qctx, cancel, ok := queryOptions(ctx, &req)
	if !ok {
		return
	}
	defer cancel()
	registry, err := promquery.LoadRegistry(qctx, req.ProjectId)
	if err != nil {
		registryFailed(ctx, qctx, err)
		return
	}
	req.Counters = promquery.Counters(registry)

	spanCtx, span := traceway.StartSpan(qctx, "promql query")
	err = promquery.Run(spanCtx, req, func(res promquery.Result) error {
		value, warnings := limitResult(res.Value, limit)
		prometheusSuccess(ctx, prometheusQueryData{ResultType: res.Value.Type(), Result: prometheusResult(value)}, append(res.Warnings, warnings...), res.Infos)
		return nil
	})
	span.End()
	if err != nil {
		prometheusFailWith(ctx, err)
	}
}

// limitResult keeps the first limit series of a result, as the limit parameter of
// Prometheus' query endpoints does.
func limitResult(v parser.Value, limit int) (parser.Value, []string) {
	if limit <= 0 {
		return v, nil
	}
	switch r := v.(type) {
	case promql.Matrix:
		if len(r) > limit {
			return r[:limit], []string{"results truncated due to limit"}
		}
	case promql.Vector:
		if len(r) > limit {
			return r[:limit], []string{"results truncated due to limit"}
		}
	}
	return v, nil
}

// prometheusResult keeps an empty result a JSON array, as Prometheus sends it.
func prometheusResult(v parser.Value) any {
	switch r := v.(type) {
	case promql.Matrix:
		if r == nil {
			return promql.Matrix{}
		}
	case promql.Vector:
		if r == nil {
			return promql.Vector{}
		}
	}
	return v
}

func (c *prometheusAPIController) metadataRequest(ctx *gin.Context, requireMatch bool) (promquery.SeriesRequest, bool) {
	projectId, ok := prometheusProject(ctx)
	if !ok || !prometheusForm(ctx) {
		return promquery.SeriesRequest{}, false
	}
	form := ctx.Request.Form
	end, err := parsePrometheusTime(form.Get("end"), time.Now().UTC())
	if err != nil {
		prometheusBadData(ctx, "invalid parameter \"end\": %v", err)
		return promquery.SeriesRequest{}, false
	}
	start, err := parsePrometheusTime(form.Get("start"), end.Add(-prometheusDefaultMetadataRange))
	if err != nil {
		prometheusBadData(ctx, "invalid parameter \"start\": %v", err)
		return promquery.SeriesRequest{}, false
	}
	if end.Before(start) {
		prometheusBadData(ctx, "end timestamp must not be before start time")
		return promquery.SeriesRequest{}, false
	}
	// Clients such as Grafana ask for every label since the epoch; nothing older
	// than the longest metric range is read.
	if end.Sub(start) > metricQueryMaxRange {
		start = end.Add(-metricQueryMaxRange)
	}
	req := promquery.SeriesRequest{ProjectId: projectId, Start: start, End: end}
	if len(form["match[]"]) > promquery.MaxMatchSelectors {
		prometheusBadData(ctx, "%d match[] selectors were sent; send at most %d", len(form["match[]"]), promquery.MaxMatchSelectors)
		return promquery.SeriesRequest{}, false
	}
	for _, selector := range form["match[]"] {
		matchers, err := promquery.ParseMatchers(selector)
		if err != nil {
			prometheusFailWith(ctx, err)
			return promquery.SeriesRequest{}, false
		}
		req.Matchers = append(req.Matchers, matchers)
	}
	if requireMatch && len(req.Matchers) == 0 {
		prometheusBadData(ctx, "no match[] parameter provided")
		return promquery.SeriesRequest{}, false
	}
	return req, true
}

func prometheusLimit(ctx *gin.Context) (int, bool) {
	raw := ctx.Request.Form.Get("limit")
	if raw == "" {
		return 0, true
	}
	limit, err := strconv.Atoi(raw)
	if err != nil || limit < 0 {
		prometheusBadData(ctx, "limit must be a non-negative number")
		return 0, false
	}
	return limit, true
}

func limitStrings(values []string, limit int) ([]string, []string) {
	if limit > 0 && len(values) > limit {
		return values[:limit], []string{"results truncated due to limit"}
	}
	return values, nil
}

func (c *prometheusAPIController) Series(ctx *gin.Context) {
	req, ok := c.metadataRequest(ctx, true)
	if !ok {
		return
	}
	limit, ok := prometheusLimit(ctx)
	if !ok {
		return
	}
	series, warnings, err := promquery.Series(ctx.Request.Context(), req)
	if err != nil {
		prometheusFailWith(ctx, err)
		return
	}
	if limit > 0 && len(series) > limit {
		series, warnings = series[:limit], append(warnings, "results truncated due to limit")
	}
	if series == nil {
		series = []labels.Labels{}
	}
	prometheusSuccess(ctx, series, warnings, nil)
}

func (c *prometheusAPIController) Labels(ctx *gin.Context) {
	req, ok := c.metadataRequest(ctx, false)
	if !ok {
		return
	}
	limit, ok := prometheusLimit(ctx)
	if !ok {
		return
	}
	names, warnings, err := promquery.LabelNames(ctx.Request.Context(), req)
	if err != nil {
		prometheusFailWith(ctx, err)
		return
	}
	names, limited := limitStrings(names, limit)
	prometheusSuccess(ctx, names, append(warnings, limited...), nil)
}

func (c *prometheusAPIController) LabelValues(ctx *gin.Context) {
	name := ctx.Param("name")
	// A client asks for a label whose name is not a classic one in Prometheus'
	// value encoding: U__ followed by the name with _<hex>_ for each such character.
	if strings.HasPrefix(name, "U__") {
		name = model.UnescapeName(name, model.ValueEncodingEscaping)
	}
	req, ok := c.metadataRequest(ctx, false)
	if !ok {
		return
	}
	limit, ok := prometheusLimit(ctx)
	if !ok {
		return
	}
	values, warnings, err := promquery.LabelValues(ctx.Request.Context(), req, name)
	if err != nil {
		prometheusFailWith(ctx, err)
		return
	}
	values, limited := limitStrings(values, limit)
	prometheusSuccess(ctx, values, append(warnings, limited...), nil)
}

type prometheusMetadata struct {
	Type string `json:"type"`
	Help string `json:"help"`
	Unit string `json:"unit"`
}

func (c *prometheusAPIController) Metadata(ctx *gin.Context) {
	projectId, ok := prometheusProject(ctx)
	if !ok || !prometheusForm(ctx) {
		return
	}
	limit, ok := prometheusLimit(ctx)
	if !ok {
		return
	}
	rctx, cancel := context.WithTimeout(ctx.Request.Context(), promquery.QueryTimeout)
	defer cancel()
	registry, err := promquery.LoadRegistry(rctx, projectId)
	if err != nil {
		registryFailed(ctx, rctx, err)
		return
	}
	metadata := func(r *models.MetricRegistry) []prometheusMetadata {
		return []prometheusMetadata{{Type: prometheusMetricType(r.MetricType), Help: r.Description, Unit: r.Unit}}
	}
	sort.Slice(registry, func(i, j int) bool { return registry[i].Name < registry[j].Name })
	data := map[string][]prometheusMetadata{}
	if only := ctx.Request.Form.Get("metric"); only != "" {
		// The metric stored under the name asked for wins over one whose name only
		// escapes to it, as in a query.
		var found *models.MetricRegistry
		for _, r := range registry {
			if r.Name == only {
				found = r
				break
			}
			if found == nil && promquery.MetricNameMatches(r.Name, only) {
				found = r
			}
		}
		if found != nil {
			data[only] = metadata(found)
		}
		prometheusSuccess(ctx, data, nil, nil)
		return
	}
	for _, r := range registry {
		if limit > 0 && len(data) >= limit {
			break
		}
		data[r.Name] = metadata(r)
	}
	prometheusSuccess(ctx, data, nil, nil)
}

func prometheusMetricType(metricType string) string {
	switch metricType {
	case models.MetricTypeCounter, models.MetricTypeGauge, models.MetricTypeHistogram:
		return metricType
	}
	return "unknown"
}

func (c *prometheusAPIController) BuildInfo(ctx *gin.Context) {
	prometheusSuccess(ctx, gin.H{
		"version":   prometheusCompatibleVersion,
		"revision":  "traceway",
		"branch":    "",
		"buildUser": "",
		"buildDate": "",
		"goVersion": runtime.Version(),
	}, nil, nil)
}

// QueryExemplars answers that there are none: exemplars of client metrics point
// at sessions, which a Prometheus client cannot open.
func (c *prometheusAPIController) QueryExemplars(ctx *gin.Context) {
	prometheusSuccess(ctx, []any{}, nil, nil)
}

func (c *prometheusAPIController) FormatQuery(ctx *gin.Context) {
	if !prometheusForm(ctx) {
		return
	}
	expr, err := promquery.ParseExpr(ctx.Request.Form.Get("query"))
	if err != nil {
		prometheusBadData(ctx, "invalid parameter \"query\": %v", err)
		return
	}
	prometheusSuccess(ctx, expr.Pretty(0), nil, nil)
}
