package controllers

import (
	"errors"
	"fmt"
	"net/http"
	"strconv"
	"strings"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/google/uuid"
	"github.com/prometheus/prometheus/model/labels"
	"github.com/prometheus/prometheus/promql"
	promparser "github.com/prometheus/prometheus/promql/parser"
	"github.com/tracewayapp/traceway/backend/v2/app/logquery"
	"github.com/tracewayapp/traceway/backend/v2/app/middleware"
	"github.com/tracewayapp/traceway/backend/v2/app/traceway"
)

// lokiAPIController serves the read side of Grafana Loki's HTTP API
// (https://grafana.com/docs/loki/latest/reference/loki-http-api/) over one
// project's logs, so Grafana and other LogQL clients can use Traceway as a Loki
// data source at /api/loki/<projectId>.
type lokiAPIController struct{}

var LokiAPIController = lokiAPIController{}

// lokiCompatibleVersion is the Loki release whose API this follows. Grafana reads
// it from buildinfo to decide which features to offer.
const lokiCompatibleVersion = "3.4.0"

// The range the label endpoints read when a client sends none, as in Loki.
const lokiDefaultMetadataRange = 6 * time.Hour

// The range a query reads when a client sends no start, as in Loki.
const lokiDefaultQueryRange = time.Hour

// categorizeLabels is the encoding flag with which a client asks for each line's
// structured metadata and parsed labels apart from its stream labels.
const categorizeLabels = "categorize-labels"

type lokiResponse struct {
	Status string `json:"status"`
	Data   any    `json:"data"`
}

// lokiQueryData keeps encodingFlags ahead of the result: Grafana reads the
// response as a stream and picks how to parse the streams from the flags it has
// seen by then.
type lokiQueryData struct {
	EncodingFlags []string `json:"encodingFlags,omitempty"`
	ResultType    string   `json:"resultType"`
	Result        any      `json:"result"`
	Stats         any      `json:"stats"`
}

type lokiStats struct {
	Summary lokiSummary `json:"summary"`
}

type lokiSummary struct {
	BytesProcessedPerSecond int64   `json:"bytesProcessedPerSecond"`
	LinesProcessedPerSecond int64   `json:"linesProcessedPerSecond"`
	TotalBytesProcessed     int64   `json:"totalBytesProcessed"`
	TotalLinesProcessed     int64   `json:"totalLinesProcessed"`
	ExecTime                float64 `json:"execTime"`
	TotalEntriesReturned    int     `json:"totalEntriesReturned"`
}

func lokiStatsOf(s logquery.Stats, returned int) lokiStats {
	summary := lokiSummary{
		TotalBytesProcessed:  s.BytesRead,
		TotalLinesProcessed:  s.LinesRead,
		ExecTime:             s.Duration.Seconds(),
		TotalEntriesReturned: returned,
	}
	if secs := s.Duration.Seconds(); secs > 0 {
		summary.BytesProcessedPerSecond = int64(float64(s.BytesRead) / secs)
		summary.LinesProcessedPerSecond = int64(float64(s.LinesRead) / secs)
	}
	return lokiStats{Summary: summary}
}

// lokiFail answers an error as Loki does: the message as plain text.
func lokiFail(c *gin.Context, err error) {
	status := http.StatusBadRequest
	var qerr *logquery.Error
	if errors.As(err, &qerr) {
		switch qerr.Type {
		case logquery.ErrorTimeout:
			status = http.StatusGatewayTimeout
		case logquery.ErrorCanceled:
			status = statusClientClosedRequest
		case logquery.ErrorInternal:
			status = http.StatusInternalServerError
		}
	} else {
		status = http.StatusInternalServerError
	}
	if status == http.StatusInternalServerError {
		_ = c.Error(traceway.NewStackTraceErrorf("loki API: %w", err))
		err = errors.New("the logs could not be read")
	}
	c.String(status, "%s", err.Error())
}

func lokiBadData(c *gin.Context, format string, args ...any) {
	c.String(http.StatusBadRequest, format, args...)
}

func lokiForm(c *gin.Context) bool {
	if err := c.Request.ParseForm(); err != nil {
		var tooLarge *http.MaxBytesError
		if errors.As(err, &tooLarge) {
			c.String(http.StatusRequestEntityTooLarge, "the request body is too large")
			return false
		}
		lokiBadData(c, "invalid parameters: %v", err)
		return false
	}
	return true
}

func lokiProject(c *gin.Context) (uuid.UUID, bool) {
	projectId, err := middleware.GetProjectId(c)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("RequireProjectAccess middleware must be applied: %w", err))
		return uuid.Nil, false
	}
	return projectId, true
}

// parseLokiTime reads a timestamp the ways Loki does: nanoseconds since the epoch,
// seconds when it has ten digits or fewer, fractional seconds, or RFC 3339.
func parseLokiTime(value string, fallback time.Time) (time.Time, error) {
	if value == "" {
		return fallback, nil
	}
	var t time.Time
	if whole, frac, ok := strings.Cut(value, "."); ok && !strings.Contains(value, "T") {
		sec, err := strconv.ParseInt(whole, 10, 64)
		if err != nil || len(frac) == 0 || len(frac) > 9 || strings.Trim(frac, "0123456789") != "" {
			return time.Time{}, fmt.Errorf("invalid fractional seconds %q", value)
		}
		ns, _ := strconv.ParseInt(frac+strings.Repeat("0", 9-len(frac)), 10, 64)
		if strings.HasPrefix(whole, "-") {
			ns = -ns
		}
		t = time.Unix(sec, ns)
	} else if n, err := strconv.ParseInt(value, 10, 64); err == nil {
		if len(strings.TrimLeft(value, "+-")) <= 10 {
			t = time.Unix(n, 0)
		} else {
			t = time.Unix(0, n)
		}
	} else {
		var err error
		t, err = time.Parse(time.RFC3339Nano, value)
		if err != nil {
			return time.Time{}, fmt.Errorf("cannot parse %q to a valid timestamp", value)
		}
	}
	if !time.Unix(0, t.UnixNano()).Equal(t) {
		return time.Time{}, fmt.Errorf("timestamp %q outside nanosecond range", value)
	}
	return t.UTC(), nil
}

func lokiBounds(c *gin.Context, defaultRange time.Duration) (time.Time, time.Time, bool) {
	form := c.Request.Form
	end, err := parseLokiTime(form.Get("end"), time.Now().UTC())
	if err != nil {
		lokiBadData(c, "invalid end: %v", err)
		return time.Time{}, time.Time{}, false
	}
	if raw := form.Get("since"); raw != "" && form.Get("start") == "" {
		defaultRange, err = parsePrometheusDuration(raw)
		if err != nil || defaultRange < 0 {
			lokiBadData(c, "invalid since: %s", raw)
			return time.Time{}, time.Time{}, false
		}
	}
	start, err := parseLokiTime(form.Get("start"), end.Add(-defaultRange))
	switch {
	case err != nil:
		lokiBadData(c, "invalid start: %v", err)
	case end.Before(start):
		lokiBadData(c, "the end timestamp must not be before the start time")
	case !time.Unix(0, start.UnixNano()).Equal(start) || start.UnixNano() == -1<<63:
		lokiBadData(c, "start outside nanosecond range")
	default:
		return start, end, true
	}
	return time.Time{}, time.Time{}, false
}

func lokiLimit(c *gin.Context) (int, bool) {
	raw := c.Request.Form.Get("limit")
	if raw == "" {
		return logquery.DefaultLimit, true
	}
	limit, err := strconv.Atoi(raw)
	if err != nil || limit <= 0 {
		lokiBadData(c, "limit must be a positive number")
		return 0, false
	}
	if limit > logquery.MaxLimit {
		lokiBadData(c, "max entries limit per query exceeded, limit > max_entries_limit_per_query (%d > %d)", limit, logquery.MaxLimit)
		return 0, false
	}
	return limit, true
}

func lokiForward(c *gin.Context) (bool, bool) {
	switch strings.ToLower(c.Request.Form.Get("direction")) {
	case "", "backward":
		return false, true
	case "forward":
		return true, true
	}
	lokiBadData(c, "invalid direction %q: must be forward or backward", c.Request.Form.Get("direction"))
	return false, false
}

func lokiCategorize(c *gin.Context) bool {
	for _, flag := range strings.Split(c.GetHeader("X-Loki-Response-Encoding-Flags"), ",") {
		if strings.TrimSpace(flag) == categorizeLabels {
			return true
		}
	}
	return false
}

func (l lokiAPIController) parse(c *gin.Context) (*logquery.Query, bool) {
	text := c.Request.Form.Get("query")
	if strings.TrimSpace(text) == "" {
		lokiBadData(c, "query parameter is required")
		return nil, false
	}
	q, err := logquery.Parse(text)
	if err != nil {
		lokiFail(c, err)
		return nil, false
	}
	return q, true
}

func (l lokiAPIController) QueryRange(c *gin.Context) {
	projectId, ok := lokiProject(c)
	if !ok || !lokiForm(c) {
		return
	}
	form := c.Request.Form
	start, end, ok := lokiBounds(c, lokiDefaultQueryRange)
	if !ok {
		return
	}
	if end.Sub(start) > logquery.MaxRange {
		lokiBadData(c, "the query time range exceeds the limit (query length: %s, limit: %s)", end.Sub(start), logquery.MaxRange)
		return
	}
	q, ok := l.parse(c)
	if !ok {
		return
	}
	if q.Log != nil {
		l.runLogs(c, projectId, q.Log, start, end)
		return
	}
	step := defaultLokiStep(start, end)
	var err error
	if raw := form.Get("step"); raw != "" {
		if step, err = parsePrometheusDuration(raw); err != nil {
			lokiBadData(c, "invalid step: %v", err)
			return
		}
	}
	if step <= 0 {
		lokiBadData(c, "zero or negative query resolution step widths are not accepted. Try a positive integer")
		return
	}
	if step < time.Millisecond {
		lokiBadData(c, "the query resolution step must be at least 1ms")
		return
	}
	l.runMetric(c, logquery.MetricRequest{ProjectId: projectId, Query: q.Metric, Text: form.Get("query"), Start: start, End: end, Step: step})
}

// defaultLokiStep is the step Loki picks when a client sends none: about 250
// points over the range, in whole seconds.
func defaultLokiStep(start, end time.Time) time.Duration {
	return max(time.Second, (end.Sub(start) / 250).Truncate(time.Second))
}

func (l lokiAPIController) Query(c *gin.Context) {
	projectId, ok := lokiProject(c)
	if !ok || !lokiForm(c) {
		return
	}
	ts, err := parseLokiTime(c.Request.Form.Get("time"), time.Now().UTC())
	if err != nil {
		lokiBadData(c, "invalid time: %v", err)
		return
	}
	q, ok := l.parse(c)
	if !ok {
		return
	}
	if q.Log != nil {
		lokiBadData(c, "log queries are not supported as an instant query type, please change your query to a range query type")
		return
	}
	l.runMetric(c, logquery.MetricRequest{ProjectId: projectId, Query: q.Metric, Text: c.Request.Form.Get("query"), Start: ts, End: ts})
}

type lokiStream struct {
	Stream map[string]string `json:"stream"`
	Values [][]any           `json:"values"`
	labels labels.Labels
}

type lokiEntryLabels struct {
	StructuredMetadata map[string]string `json:"structuredMetadata,omitempty"`
	Parsed             map[string]string `json:"parsed,omitempty"`
}

func (l lokiAPIController) runLogs(c *gin.Context, projectId uuid.UUID, expr *logquery.LogExpr, start, end time.Time) {
	limit, ok := lokiLimit(c)
	if !ok {
		return
	}
	forward, ok := lokiForward(c)
	if !ok {
		return
	}
	var interval time.Duration
	if raw := c.Request.Form.Get("interval"); raw != "" {
		var err error
		interval, err = parsePrometheusDuration(raw)
		if err != nil || interval < 0 {
			lokiBadData(c, "invalid interval: %s", raw)
			return
		}
	}
	spanCtx, span := traceway.StartSpan(c.Request.Context(), "logql log query")
	res, err := logquery.RunLogs(spanCtx, logquery.LogsRequest{Interval: interval, ProjectId: projectId, Expr: expr, Start: start, End: end, Limit: limit, Forward: forward})
	span.End()
	if err != nil {
		lokiFail(c, err)
		return
	}
	categorize := lokiCategorize(c)
	streams := []*lokiStream{}
	byKey := map[uint64][]*lokiStream{}
	for _, e := range res.Entries {
		key := e.Stream
		if !categorize {
			key = mergeLabels(e.Stream, e.Meta, e.Parsed)
		}
		h := key.Hash()
		var stream *lokiStream
		for _, s := range byKey[h] {
			if labels.Equal(s.labels, key) {
				stream = s
				break
			}
		}
		if stream == nil {
			stream = &lokiStream{Stream: key.Map(), Values: [][]any{}, labels: key}
			byKey[h] = append(byKey[h], stream)
			streams = append(streams, stream)
		}
		value := []any{strconv.FormatInt(e.Time.UnixNano(), 10), e.Line}
		// A categorized line always has the third element, as Loki writes it:
		// Grafana reads one whether or not the line has labels in it.
		if categorize {
			value = append(value, lokiEntryLabels{StructuredMetadata: nonEmptyMap(e.Meta), Parsed: nonEmptyMap(e.Parsed)})
		}
		stream.Values = append(stream.Values, value)
	}
	data := lokiQueryData{ResultType: "streams", Result: streams, Stats: lokiStatsOf(res.Stats, len(res.Entries))}
	if categorize {
		data.EncodingFlags = []string{categorizeLabels}
	}
	c.JSON(http.StatusOK, lokiResponse{Status: "success", Data: data})
}

func mergeLabels(sets ...labels.Labels) labels.Labels {
	b := labels.NewBuilder(labels.EmptyLabels())
	for _, set := range sets {
		set.Range(func(l labels.Label) { b.Set(l.Name, l.Value) })
	}
	return b.Labels()
}

func nonEmptyMap(ls labels.Labels) map[string]string {
	if ls.IsEmpty() {
		return nil
	}
	return ls.Map()
}

func (l lokiAPIController) runMetric(c *gin.Context, req logquery.MetricRequest) {
	spanCtx, span := traceway.StartSpan(c.Request.Context(), "logql metric query")
	defer span.End()
	err := logquery.RunMetric(spanCtx, req, func(res logquery.MetricResult) error {
		returned := 0
		switch v := res.Value.(type) {
		case promql.Matrix:
			returned = len(v)
		case promql.Vector:
			returned = len(v)
		}
		c.JSON(http.StatusOK, lokiResponse{Status: "success", Data: lokiQueryData{
			ResultType: string(res.Value.Type()),
			Result:     prometheusResult(res.Value),
			Stats:      lokiStatsOf(res.Stats, returned),
		}})
		return nil
	})
	if err != nil {
		lokiFail(c, err)
	}
}

func (l lokiAPIController) metadataRequest(c *gin.Context, selectorParams ...string) (logquery.MetadataRequest, bool) {
	projectId, ok := lokiProject(c)
	if !ok || !lokiForm(c) {
		return logquery.MetadataRequest{}, false
	}
	form := c.Request.Form
	start, end, ok := lokiBounds(c, lokiDefaultMetadataRange)
	if !ok {
		return logquery.MetadataRequest{}, false
	}
	if end.Sub(start) > logquery.MaxRange {
		start = end.Add(-logquery.MaxRange)
	}
	req := logquery.MetadataRequest{ProjectId: projectId, Start: start, End: end}
	count := 0
	for _, param := range selectorParams {
		count += len(form[param])
	}
	if count > logquery.MaxSelectors {
		lokiBadData(c, "%d selectors were sent; send at most %d", count, logquery.MaxSelectors)
		return logquery.MetadataRequest{}, false
	}
	for _, param := range selectorParams {
		for _, selector := range form[param] {
			matchers, err := logquery.ParseSelector(selector)
			if err != nil {
				lokiBadData(c, "invalid %s: %v", param, err)
				return logquery.MetadataRequest{}, false
			}
			if matchers != nil {
				req.Selectors = append(req.Selectors, matchers)
			}
		}
	}
	return req, true
}

func (l lokiAPIController) Labels(c *gin.Context) {
	req, ok := l.metadataRequest(c, "query")
	if !ok {
		return
	}
	names, err := logquery.LabelNames(c.Request.Context(), req)
	if err != nil {
		lokiFail(c, err)
		return
	}
	c.JSON(http.StatusOK, lokiResponse{Status: "success", Data: names})
}

func (l lokiAPIController) LabelValues(c *gin.Context) {
	req, ok := l.metadataRequest(c, "query")
	if !ok {
		return
	}
	values, err := logquery.LabelValues(c.Request.Context(), req, c.Param("name"))
	if err != nil {
		lokiFail(c, err)
		return
	}
	c.JSON(http.StatusOK, lokiResponse{Status: "success", Data: values})
}

func (l lokiAPIController) Series(c *gin.Context) {
	req, ok := l.metadataRequest(c, "match[]", "match")
	if !ok {
		return
	}
	series, err := logquery.Series(c.Request.Context(), req)
	if err != nil {
		lokiFail(c, err)
		return
	}
	data := make([]map[string]string, len(series))
	for i, s := range series {
		data[i] = s.Map()
	}
	c.JSON(http.StatusOK, lokiResponse{Status: "success", Data: data})
}

// IndexStats estimates what a query reads, which Grafana shows before running it.
func (l lokiAPIController) IndexStats(c *gin.Context) {
	req, ok := l.metadataRequest(c, "query")
	if !ok {
		return
	}
	stats, err := logquery.EstimateStats(c.Request.Context(), req)
	if err != nil {
		lokiFail(c, err)
		return
	}
	c.JSON(http.StatusOK, stats)
}

func (l lokiAPIController) DetectedFields(c *gin.Context) {
	req, ok := l.metadataRequest(c, "query")
	if !ok {
		return
	}
	fields, err := logquery.DetectedFields(c.Request.Context(), req)
	if err != nil {
		lokiFail(c, err)
		return
	}
	c.JSON(http.StatusOK, gin.H{"fields": fields, "limit": len(fields)})
}

// DetectedLabels, Patterns and Volume answer that there is nothing to show: they
// serve Grafana's Logs Drilldown app, which Traceway does not support, and an
// empty answer keeps Explore working.
func (l lokiAPIController) DetectedLabels(c *gin.Context) {
	c.JSON(http.StatusOK, gin.H{"detectedLabels": []any{}})
}

func (l lokiAPIController) Patterns(c *gin.Context) {
	c.JSON(http.StatusOK, gin.H{"status": "success", "data": []any{}})
}

func (l lokiAPIController) Volume(c *gin.Context) {
	c.JSON(http.StatusOK, lokiResponse{Status: "success", Data: lokiQueryData{ResultType: string(promparser.ValueTypeVector), Result: promql.Vector{}, Stats: lokiStats{}}})
}

func (l lokiAPIController) VolumeRange(c *gin.Context) {
	c.JSON(http.StatusOK, lokiResponse{Status: "success", Data: lokiQueryData{ResultType: string(promparser.ValueTypeMatrix), Result: promql.Matrix{}, Stats: lokiStats{}}})
}

func (l lokiAPIController) BuildInfo(c *gin.Context) {
	c.JSON(http.StatusOK, gin.H{
		"version":   lokiCompatibleVersion,
		"revision":  "traceway",
		"branch":    "",
		"buildUser": "",
		"buildDate": "",
		"goVersion": "",
	})
}
