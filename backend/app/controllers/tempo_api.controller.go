package controllers

import (
	"context"
	"encoding/hex"
	"encoding/json"
	"errors"
	"net/http"
	"runtime"
	"strconv"
	"strings"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
	"github.com/tracewayapp/traceway/backend/v2/app/tracequery"
	"github.com/tracewayapp/traceway/backend/v2/app/traceway"
	commonpb "go.opentelemetry.io/proto/otlp/common/v1"
	resourcepb "go.opentelemetry.io/proto/otlp/resource/v1"
	tracepb "go.opentelemetry.io/proto/otlp/trace/v1"
	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/encoding/protowire"
	"google.golang.org/protobuf/proto"
)

// tempoAPIController serves the read side of Grafana Tempo's HTTP API
// (https://grafana.com/docs/tempo/latest/api_docs/) over one project's spans,
// so Grafana and other TraceQL clients can use Traceway as a Tempo data source
// at /api/tempo/<projectId>.
type tempoAPIController struct{}

var TempoAPIController = tempoAPIController{}

func registerTempoReads(tempo gin.IRoutes) {
	tempo.GET("/echo", TempoAPIController.Echo)
	tempo.GET("/status/buildinfo", TempoAPIController.BuildInfo)
	tempo.GET("/search", TempoAPIController.Search)
	tempo.GET("/search/tags", TempoAPIController.SearchTags)
	tempo.GET("/v2/search/tags", TempoAPIController.SearchTagsV2)
	tempo.GET("/search/tag/:name/values", TempoAPIController.TagValues)
	tempo.GET("/v2/search/tag/:name/values", TempoAPIController.TagValuesV2)
	tempo.GET("/traces/:traceId", TempoAPIController.TraceByID)
	tempo.GET("/v2/traces/:traceId", TempoAPIController.TraceByIDV2)
	tempo.GET("/metrics/query_range", TempoAPIController.MetricsQueryRange)
	tempo.GET("/metrics/query", TempoAPIController.MetricsQuery)
}

// tempoCompatibleVersion is the Tempo release whose API this follows. Grafana
// reads it from buildinfo to decide which features to offer.
const tempoCompatibleVersion = "2.8.0"

const (
	// The range a search or a metrics query reads when the client sends none.
	tempoDefaultRange = time.Hour
	// The range the tag endpoints sample when the client sends none.
	tempoDefaultTagRange = 6 * time.Hour
	// A trace looked up without a range is looked for this far back.
	tempoTraceLookback = 30 * 24 * time.Hour
	// The points a metrics query gets when the client sends no step.
	tempoDefaultPoints = 100
)

// tempoFail answers an error as Tempo does: the message as plain text.
func tempoFail(c *gin.Context, err error) {
	status := http.StatusBadRequest
	var qerr *tracequery.Error
	if errors.As(err, &qerr) {
		switch qerr.Type {
		case tracequery.ErrorTimeout:
			status = http.StatusGatewayTimeout
		case tracequery.ErrorCanceled:
			status = statusClientClosedRequest
		case tracequery.ErrorInternal:
			status = http.StatusInternalServerError
		}
	} else {
		status = http.StatusInternalServerError
	}
	if status == http.StatusInternalServerError {
		c.AbortWithError(status, traceway.NewStackTraceErrorf("tempo API: %w", err))
		return
	}
	c.String(status, "%s", err.Error())
}

func tempoBadRequest(c *gin.Context, format string, args ...any) {
	c.String(http.StatusBadRequest, format, args...)
}

// tempoRange reads start and end (Unix seconds, nanoseconds, or RFC 3339).
func tempoRange(c *gin.Context, defaultRange time.Duration) (time.Time, time.Time, bool) {
	defaultEnd := time.Now().UTC()
	if defaultRange == tempoTraceLookback && c.Query("end") == "" {
		// A client clock can put spans ahead of the server.
		defaultEnd = defaultEnd.Add(time.Hour)
		defaultRange += time.Hour
	}
	end, err := parseLokiTime(c.Query("end"), defaultEnd)
	if err != nil {
		tempoBadRequest(c, "invalid end: %v", err)
		return time.Time{}, time.Time{}, false
	}
	start, err := parseLokiTime(c.Query("start"), end.Add(-defaultRange))
	switch {
	case err != nil:
		tempoBadRequest(c, "invalid start: %v", err)
	case end.Before(start):
		tempoBadRequest(c, "the end must not be before the start")
	default:
		return start, end, true
	}
	return time.Time{}, time.Time{}, false
}

func tempoPositive(c *gin.Context, name string, fallback, maximum int) (int, bool) {
	raw := c.Query(name)
	if raw == "" {
		return fallback, true
	}
	n, err := strconv.Atoi(raw)
	if err != nil || n < 0 {
		tempoBadRequest(c, "invalid %s: must be a positive number", name)
		return 0, false
	}
	if n == 0 {
		return fallback, true
	}
	return min(n, maximum), true
}

func (t tempoAPIController) Echo(c *gin.Context) {
	c.String(http.StatusOK, "echo")
}

func (t tempoAPIController) BuildInfo(c *gin.Context) {
	c.JSON(http.StatusOK, gin.H{
		"version":   tempoCompatibleVersion,
		"revision":  "traceway",
		"branch":    "",
		"buildUser": "",
		"buildDate": "",
		"goVersion": runtime.Version(),
	})
}

type tempoKeyValue struct {
	Key   string         `json:"key"`
	Value map[string]any `json:"value"`
	raw   tracequery.Value
}

func tempoKV(key string, v tracequery.Value) tempoKeyValue {
	return tempoKeyValue{Key: key, Value: v.AnyValue(), raw: v}
}

type tempoSpan struct {
	SpanID            string          `json:"spanID"`
	Name              string          `json:"name"`
	StartTimeUnixNano string          `json:"startTimeUnixNano"`
	DurationNanos     string          `json:"durationNanos"`
	Attributes        []tempoKeyValue `json:"attributes,omitempty"`
}

type tempoSpanSet struct {
	Spans      []tempoSpan     `json:"spans"`
	Matched    int             `json:"matched"`
	Attributes []tempoKeyValue `json:"attributes,omitempty"`
}

type tempoServiceStats struct {
	SpanCount  int `json:"spanCount"`
	ErrorCount int `json:"errorCount,omitempty"`
}

type tempoTrace struct {
	TraceID           string                       `json:"traceID"`
	RootServiceName   string                       `json:"rootServiceName"`
	RootTraceName     string                       `json:"rootTraceName,omitempty"`
	StartTimeUnixNano string                       `json:"startTimeUnixNano"`
	DurationMs        int64                        `json:"durationMs"`
	SpanSet           *tempoSpanSet                `json:"spanSet,omitempty"`
	SpanSets          []tempoSpanSet               `json:"spanSets"`
	ServiceStats      map[string]tempoServiceStats `json:"serviceStats"`
}

type tempoMetrics struct {
	InspectedTraces int64  `json:"inspectedTraces"`
	InspectedBytes  string `json:"inspectedBytes"`
	InspectedSpans  string `json:"inspectedSpans"`
	TotalJobs       int    `json:"totalJobs"`
	CompletedJobs   int    `json:"completedJobs"`
}

func tempoMetricsOf(s tracequery.Stats) tempoMetrics {
	return tempoMetrics{
		InspectedTraces: s.InspectedTraces,
		InspectedBytes:  strconv.FormatInt(s.InspectedBytes, 10),
		InspectedSpans:  strconv.FormatInt(s.InspectedSpans, 10),
		TotalJobs:       1,
		CompletedJobs:   1,
	}
}

func (t tempoAPIController) Search(c *gin.Context) {
	projectId, ok := lokiProject(c)
	if !ok {
		return
	}
	start, end, ok := tempoRange(c, tempoDefaultRange)
	if !ok {
		return
	}
	limit, ok := tempoPositive(c, "limit", tracequery.DefaultLimit, tracequery.MaxLimit)
	if !ok {
		return
	}
	spss, ok := tempoPositive(c, "spss", tracequery.DefaultSpansPerSet, tracequery.MaxSpansPerSet)
	if !ok {
		return
	}
	text := c.Query("q")
	if text == "" {
		var minDuration, maxDuration time.Duration
		for name, target := range map[string]*time.Duration{"minDuration": &minDuration, "maxDuration": &maxDuration} {
			if raw := c.Query(name); raw != "" {
				d, err := time.ParseDuration(raw)
				if err != nil {
					tempoBadRequest(c, "invalid %s: %v", name, err)
					return
				}
				*target = d
			}
		}
		var err error
		if text, err = tracequery.FromTagSearch(c.Query("tags"), minDuration, maxDuration); err != nil {
			tempoBadRequest(c, "%v", err)
			return
		}
	}
	traces, stats, err := runTempoSearch(c.Request.Context(), projectId, text, start, end, limit, spss)
	if err != nil {
		tempoFail(c, err)
		return
	}
	c.JSON(http.StatusOK, gin.H{"traces": traces, "metrics": tempoMetricsOf(stats)})
}

func runTempoSearch(ctx context.Context, projectId uuid.UUID, text string, start, end time.Time, limit, spss int) ([]tempoTrace, tracequery.Stats, error) {
	q, err := tracequery.Parse(text)
	if err != nil {
		return nil, tracequery.Stats{}, err
	}
	result, err := tracequery.Search(ctx, tracequery.SearchRequest{ProjectId: projectId, Query: q, Start: start, End: end, Limit: limit})
	if err != nil {
		return nil, tracequery.Stats{}, err
	}
	attrs := q.ResultAttributes()
	traces := make([]tempoTrace, 0, len(result.Traces))
	for _, match := range result.Traces {
		traces = append(traces, tempoTraceOf(match, attrs, spss))
	}
	return traces, result.Stats, nil
}

func tempoTraceOf(match tracequery.TraceMatch, attrs []tracequery.Attribute, spss int) tempoTrace {
	tr := match.Trace
	out := tempoTrace{
		TraceID:           tr.ID,
		RootServiceName:   tr.RootService(),
		RootTraceName:     tr.RootName(),
		StartTimeUnixNano: strconv.FormatUint(tr.Start, 10),
		DurationMs:        tr.Duration() / int64(time.Millisecond),
		SpanSets:          []tempoSpanSet{},
		ServiceStats:      map[string]tempoServiceStats{},
	}
	for _, s := range tr.Spans {
		stats := out.ServiceStats[s.ServiceName()]
		stats.SpanCount++
		if s.S.GetStatus().GetCode() == tracepb.Status_STATUS_CODE_ERROR {
			stats.ErrorCount++
		}
		out.ServiceStats[s.ServiceName()] = stats
	}
	for _, set := range match.Spansets {
		ss := tempoSpanSet{Matched: len(set.Spans), Spans: []tempoSpan{}}
		for _, s := range set.Spans[:min(spss, len(set.Spans))] {
			span := tempoSpan{
				SpanID:            s.ID,
				Name:              s.S.GetName(),
				StartTimeUnixNano: strconv.FormatUint(s.Start(), 10),
				DurationNanos:     strconv.FormatInt(s.Duration(), 10),
			}
			hasService := false
			for _, a := range attrs {
				if v := a.Value(s); !v.IsNil() {
					key := tempoAttributeKey(a)
					hasService = hasService || key == "service.name"
					span.Attributes = append(span.Attributes, tempoKV(key, v))
				}
			}
			if v := s.ServiceName(); v != "" && !hasService {
				span.Attributes = append(span.Attributes, tempoKV("service.name", tracequery.String(v)))
			}
			ss.Spans = append(ss.Spans, span)
		}
		for _, g := range set.Groups {
			ss.Attributes = append(ss.Attributes, tempoKV(g.Text, g.Value))
		}
		out.SpanSets = append(out.SpanSets, ss)
	}
	if len(out.SpanSets) > 0 {
		out.SpanSet = &out.SpanSets[0]
	}
	return out
}

// tempoAttributeKey names an attribute in a search result as Tempo does: by its
// name without the scope.
func tempoAttributeKey(a tracequery.Attribute) string {
	if a.IsIntrinsic() {
		return a.Text
	}
	return a.Name
}

func (t tempoAPIController) tagsRequest(c *gin.Context) (tracequery.TagsRequest, bool) {
	projectId, ok := lokiProject(c)
	if !ok {
		return tracequery.TagsRequest{}, false
	}
	start, end, ok := tempoRange(c, tempoDefaultTagRange)
	if !ok {
		return tracequery.TagsRequest{}, false
	}
	if end.Sub(start) > tracequery.MaxRange {
		start = end.Add(-tracequery.MaxRange)
	}
	req := tracequery.TagsRequest{ProjectId: projectId, Start: start, End: end}
	if text := c.Query("q"); text != "" {
		if len(text) > tracequery.MaxQueryLength {
			tempoBadRequest(c, "the query exceeds %d bytes", tracequery.MaxQueryLength)
			return tracequery.TagsRequest{}, false
		}
		// Grafana asks for suggestions while the filter is still being typed.
		req.Query, _ = tracequery.Parse(text)
	}
	return req, true
}

func tempoScopes(c *gin.Context) ([]string, bool, bool) {
	switch scope := c.Query("scope"); scope {
	case "", "all", "none":
		return tracequery.TagScopes, true, true
	case "intrinsic":
		return nil, true, true
	default:
		for _, s := range tracequery.TagScopes {
			if s == scope {
				return []string{scope}, false, true
			}
		}
		tempoBadRequest(c, "invalid scope %q: must be span, resource, event, link, instrumentation or intrinsic", scope)
		return nil, false, false
	}
}

func (t tempoAPIController) SearchTags(c *gin.Context) {
	req, ok := t.tagsRequest(c)
	if !ok {
		return
	}
	scopes, _, ok := tempoScopes(c)
	if !ok {
		return
	}
	tags, err := tracequery.Tags(c.Request.Context(), req)
	if err != nil {
		tempoFail(c, err)
		return
	}
	seen := map[string]bool{}
	names := []string{}
	for _, scope := range scopes {
		for _, name := range tags[scope] {
			if !seen[name] {
				seen[name] = true
				names = append(names, name)
			}
		}
	}
	c.JSON(http.StatusOK, gin.H{"tagNames": names})
}

type tempoScope struct {
	Name string   `json:"name"`
	Tags []string `json:"tags"`
}

func (t tempoAPIController) SearchTagsV2(c *gin.Context) {
	req, ok := t.tagsRequest(c)
	if !ok {
		return
	}
	scopes, intrinsics, ok := tempoScopes(c)
	if !ok {
		return
	}
	out := []tempoScope{}
	if len(scopes) == 0 {
		if err := req.Validate(); err != nil {
			tempoFail(c, err)
			return
		}
	} else {
		tags, err := tracequery.Tags(c.Request.Context(), req)
		if err != nil {
			tempoFail(c, err)
			return
		}
		for _, scope := range scopes {
			if len(tags[scope]) > 0 {
				out = append(out, tempoScope{Name: scope, Tags: tags[scope]})
			}
		}
	}
	if intrinsics {
		out = append(out, tempoScope{Name: "intrinsic", Tags: tracequery.IntrinsicTags})
	}
	c.JSON(http.StatusOK, gin.H{"scopes": out, "metrics": tempoMetricsOf(tracequery.Stats{})})
}

func (t tempoAPIController) tagValues(c *gin.Context) ([]tracequery.Value, bool) {
	req, ok := t.tagsRequest(c)
	if !ok {
		return nil, false
	}
	a, ok := tracequery.ParseTag(c.Param("name"))
	if !ok {
		tempoBadRequest(c, "invalid tag name %q", c.Param("name"))
		return nil, false
	}
	values, err := tracequery.TagValues(c.Request.Context(), req, a)
	if err != nil {
		tempoFail(c, err)
		return nil, false
	}
	if limit, err := strconv.Atoi(c.Query("limit")); err == nil && limit > 0 && limit < len(values) {
		values = values[:limit]
	}
	return values, true
}

func (t tempoAPIController) TagValues(c *gin.Context) {
	values, ok := t.tagValues(c)
	if !ok {
		return
	}
	texts := make([]string, 0, len(values))
	for _, v := range values {
		texts = append(texts, v.Text())
	}
	c.JSON(http.StatusOK, gin.H{"tagValues": texts})
}

func (t tempoAPIController) TagValuesV2(c *gin.Context) {
	values, ok := t.tagValues(c)
	if !ok {
		return
	}
	typed := make([]gin.H, 0, len(values))
	for _, v := range values {
		typed = append(typed, gin.H{"type": v.TypeName(), "value": v.Text()})
	}
	c.JSON(http.StatusOK, gin.H{"tagValues": typed, "metrics": tempoMetricsOf(tracequery.Stats{})})
}

// tempoTraceId reads a trace id as Tempo does: hex, with leading zeros left out
// at will.
func tempoTraceId(raw string) (string, bool) {
	id := shared.NormalizeTraceId(raw)
	if id == "" || len(id) > 32 {
		return "", false
	}
	if _, err := hex.DecodeString(strings.Repeat("0", len(id)%2) + id); err != nil {
		return "", false
	}
	return strings.Repeat("0", 32-len(id)) + id, true
}

func (t tempoAPIController) TraceByID(c *gin.Context) { t.traceByID(c, false) }

func (t tempoAPIController) TraceByIDV2(c *gin.Context) { t.traceByID(c, true) }

func (t tempoAPIController) traceByID(c *gin.Context, v2 bool) {
	projectId, ok := lokiProject(c)
	if !ok {
		return
	}
	traceId, ok := tempoTraceId(c.Param("traceId"))
	if !ok {
		tempoBadRequest(c, "invalid trace id %q", c.Param("traceId"))
		return
	}
	start, end, ok := tempoRange(c, tempoTraceLookback)
	if !ok {
		return
	}
	trace, partial, err := tracequery.FindTrace(c.Request.Context(), projectId, traceId, start, end)
	if err != nil {
		tempoFail(c, err)
		return
	}
	if trace == nil {
		c.String(http.StatusNotFound, "trace not found")
		return
	}
	data, err := tempoTracesData(trace)
	if err != nil {
		tempoFail(c, err)
		return
	}
	const partialMessage = "the trace has more spans than one answer holds; the rest were left out"
	if strings.Contains(c.GetHeader("Accept"), "application/protobuf") {
		body, err := proto.Marshal(data)
		if err != nil {
			tempoFail(c, err)
			return
		}
		if v2 {
			// TraceByIDResponse: the trace is field 1, the partial status field 3
			// and its message field 4. A Trace and a TracesData share their wire
			// format: field 1 holds the resource spans.
			outer := protowire.AppendTag(nil, 1, protowire.BytesType)
			outer = protowire.AppendBytes(outer, body)
			if partial {
				outer = protowire.AppendTag(outer, 3, protowire.VarintType)
				outer = protowire.AppendVarint(outer, 1)
				outer = protowire.AppendTag(outer, 4, protowire.BytesType)
				outer = protowire.AppendString(outer, partialMessage)
			}
			body = outer
		}
		c.Data(http.StatusOK, "application/protobuf", body)
		return
	}
	encoded, err := protojson.Marshal(data)
	if err != nil {
		tempoFail(c, err)
		return
	}
	var fields struct {
		ResourceSpans json.RawMessage `json:"resourceSpans"`
	}
	if err := json.Unmarshal(encoded, &fields); err != nil {
		tempoFail(c, err)
		return
	}
	if fields.ResourceSpans == nil {
		fields.ResourceSpans = json.RawMessage("[]")
	}
	if !v2 {
		c.JSON(http.StatusOK, gin.H{"batches": fields.ResourceSpans})
		return
	}
	response := gin.H{"trace": gin.H{"resourceSpans": fields.ResourceSpans}}
	if partial {
		response["status"] = "PARTIAL"
		response["message"] = partialMessage
	}
	c.JSON(http.StatusOK, response)
}

var deterministic = proto.MarshalOptions{Deterministic: true}

// tempoTracesData puts a trace's spans back under their resources and scopes.
func tempoTracesData(trace *tracequery.Trace) (*tracepb.TracesData, error) {
	data := &tracepb.TracesData{}
	type groupKey struct{ data, schema string }
	resources := map[groupKey]*tracepb.ResourceSpans{}
	scopes := map[*tracepb.ResourceSpans]map[groupKey]*tracepb.ScopeSpans{}
	for _, s := range trace.Spans {
		resourceKey, err := deterministic.Marshal(s.Context.GetResource())
		if err != nil {
			return nil, err
		}
		rkey := groupKey{string(resourceKey), s.Context.GetSchemaUrl()}
		rs := resources[rkey]
		if rs == nil {
			rs = &tracepb.ResourceSpans{Resource: s.Context.GetResource(), SchemaUrl: s.Context.GetSchemaUrl()}
			// Grafana 12 dereferences optional OTLP messages and skips
			// resources without attributes when building the trace frame.
			if len(rs.Resource.GetAttributes()) == 0 {
				rs.Resource = &resourcepb.Resource{DroppedAttributesCount: rs.Resource.GetDroppedAttributesCount(), Attributes: []*commonpb.KeyValue{{Key: "service.name", Value: tracequery.String("unknown_service").Proto()}}}
			}
			resources[rkey] = rs
			scopes[rs] = map[groupKey]*tracepb.ScopeSpans{}
			data.ResourceSpans = append(data.ResourceSpans, rs)
		}
		scope := s.Context.GetScopeSpans()[0]
		scopeKey, err := deterministic.Marshal(scope.GetScope())
		if err != nil {
			return nil, err
		}
		skey := groupKey{string(scopeKey), scope.GetSchemaUrl()}
		ss := scopes[rs][skey]
		if ss == nil {
			ss = &tracepb.ScopeSpans{Scope: scope.GetScope(), SchemaUrl: scope.GetSchemaUrl()}
			if ss.Scope == nil {
				ss.Scope = &commonpb.InstrumentationScope{}
			}
			scopes[rs][skey] = ss
			rs.ScopeSpans = append(rs.ScopeSpans, ss)
		}
		span := s.S
		if span.Status == nil {
			span = proto.CloneOf(span)
			span.Status = &tracepb.Status{}
		}
		ss.Spans = append(ss.Spans, span)
	}
	return data, nil
}

type tempoSample struct {
	TimestampMs string  `json:"timestampMs"`
	Value       float64 `json:"value"`
}

type tempoExemplar struct {
	Labels      []tempoKeyValue `json:"labels"`
	Value       float64         `json:"value"`
	TimestampMs string          `json:"timestampMs"`
}

type tempoSeries struct {
	Labels    []tempoKeyValue `json:"labels"`
	Samples   []tempoSample   `json:"samples,omitempty"`
	Value     *float64        `json:"value,omitempty"`
	Exemplars []tempoExemplar `json:"exemplars,omitempty"`
}

// The exemplars a metrics query returns when the client does not say, and the
// most it may ask for.
const (
	tempoDefaultExemplars = 100
	tempoMaxExemplars     = 1_000
)

func (t tempoAPIController) MetricsQueryRange(c *gin.Context) { t.metrics(c, false) }

func (t tempoAPIController) MetricsQuery(c *gin.Context) { t.metrics(c, true) }

func (t tempoAPIController) metrics(c *gin.Context, instant bool) {
	projectId, ok := lokiProject(c)
	if !ok {
		return
	}
	start, end, ok := tempoRange(c, tempoDefaultRange)
	if !ok {
		return
	}
	text := c.Query("q")
	if text == "" {
		text = c.Query("query")
	}
	if text == "" {
		tempoBadRequest(c, "the q parameter is required")
		return
	}
	instant = instant || c.Query("instant") == "true"
	var step time.Duration
	if raw := c.Query("step"); raw != "" && !instant {
		var err error
		if step, err = parsePrometheusDuration(raw); err != nil || step <= 0 {
			tempoBadRequest(c, "invalid step %q", raw)
			return
		}
	}
	exemplars := tempoDefaultExemplars
	if raw := c.Query("exemplars"); raw != "" {
		n, err := strconv.Atoi(raw)
		if err != nil || n < 0 {
			tempoBadRequest(c, "invalid exemplars %q", raw)
			return
		}
		exemplars = min(n, tempoMaxExemplars)
	}
	result, err := runTempoMetrics(c.Request.Context(), projectId, text, start, end, step, exemplars, 0, instant)
	if err != nil {
		tempoFail(c, err)
		return
	}
	series := make([]tempoSeries, 0, len(result.Series))
	for _, s := range result.Series {
		out := tempoSeries{Labels: []tempoKeyValue{}}
		for _, l := range s.Labels {
			out.Labels = append(out.Labels, tempoKV(l.Key, l.Value))
		}
		if instant {
			if len(s.Samples) == 0 {
				continue
			}
			v := s.Samples[len(s.Samples)-1].V
			out.Value = &v
		} else {
			for _, sample := range s.Samples {
				out.Samples = append(out.Samples, tempoSample{TimestampMs: strconv.FormatInt(sample.T.UnixMilli(), 10), Value: sample.V})
			}
		}
		for _, e := range s.Exemplars {
			out.Exemplars = append(out.Exemplars, tempoExemplar{Labels: tempoExemplarLabels(e), Value: e.V, TimestampMs: strconv.FormatInt(e.T.UnixMilli(), 10)})
		}
		series = append(series, out)
	}
	c.JSON(http.StatusOK, gin.H{"series": series, "metrics": tempoMetricsOf(result.Stats)})
}

// tempoExemplarLabels name an exemplar's span by the intrinsics Grafana reads.
func tempoExemplarLabels(e tracequery.Exemplar) []tempoKeyValue {
	return []tempoKeyValue{tempoKV("trace:id", tracequery.String(e.TraceID)), tempoKV("span:id", tracequery.String(e.SpanID))}
}

// runTempoMetrics evaluates a metrics query. A range query without a step gets
// a hundredth of the range, at least a second.
func runTempoMetrics(ctx context.Context, projectId uuid.UUID, text string, start, end time.Time, step time.Duration, exemplars, maxSeries int, instant bool) (*tracequery.MetricsResult, error) {
	q, err := tracequery.Parse(text)
	if err != nil {
		return nil, err
	}
	req := tracequery.MetricsRequest{ProjectId: projectId, Query: q, Start: start, End: end, Step: step, Exemplars: exemplars, MaxSeries: maxSeries}
	if instant {
		req.Step = 0
	} else if req.Step <= 0 {
		req.Step = max(time.Second, (end.Sub(start) / tempoDefaultPoints).Truncate(time.Second))
	} else if req.Step < time.Millisecond {
		return nil, &tracequery.Error{Type: tracequery.ErrorBadData, Err: errors.New("Tempo sample timestamps require a step of at least 1ms")}
	}
	return tracequery.Metrics(ctx, req)
}
