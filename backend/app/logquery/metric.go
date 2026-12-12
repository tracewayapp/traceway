package logquery

import (
	"context"
	"errors"
	"fmt"
	"math"
	"regexp"
	"slices"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/google/uuid"
	"github.com/prometheus/common/model"
	"github.com/prometheus/prometheus/model/labels"
	"github.com/prometheus/prometheus/promql"
	promparser "github.com/prometheus/prometheus/promql/parser"
	"github.com/prometheus/prometheus/storage"
	"github.com/prometheus/prometheus/util/annotations"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
)

// MetricQuery is a metric query split in two: its range aggregations, which read
// logs, and the PromQL around them, in which each one is the selector
// __logql_<index>__.
type MetricQuery struct {
	Expr promparser.Expr
	Aggs []*RangeAgg
}

const placeholderPrefix = "__logql_"

func placeholder(i int) string { return placeholderPrefix + strconv.Itoa(i) + "__" }

var placeholderRe = regexp.MustCompile(`^__logql_(\d+)__$`)

var promParser = promparser.NewParser(promparser.Options{})

func parseMetric(query string, tokens []token, dashboard bool) (*MetricQuery, error) {
	mq := &MetricQuery{}
	var rewritten strings.Builder
	last := 0
	for i := 0; i < len(tokens); i++ {
		t := tokens[i]
		if t.is("{") {
			return nil, errAt(t.pos, "a stream selector can only appear in a log query or inside a range aggregation such as count_over_time({...}[5m])")
		}
		if t.kind != tokIdent {
			continue
		}
		if placeholderRe.MatchString(t.text) {
			return nil, errAt(t.pos, "reserved selector name")
		}
		if _, ok := rangeFuncs[t.text]; !ok || !tokens[i+1].is("(") {
			continue
		}
		p := &parser{tokens: tokens, i: i + 1, dashboard: dashboard}
		agg, err := p.parseRangeAgg(t)
		if err != nil {
			return nil, err
		}
		end := tokens[p.i-1].end
		rewritten.WriteString(query[last:t.pos])
		rewritten.WriteString(placeholder(len(mq.Aggs)))
		mq.Aggs = append(mq.Aggs, agg)
		last = end
		i = p.i - 1
	}
	rewritten.WriteString(query[last:])
	expr, err := promParser.ParseExpr(rewritten.String())
	if err != nil {
		if len(mq.Aggs) == 0 {
			return nil, err
		}
		return nil, fmt.Errorf("%v (in the query with its range aggregations read as %s)", err, rewritten.String())
	}
	if expr.Type() != promparser.ValueTypeVector && expr.Type() != promparser.ValueTypeScalar {
		return nil, errors.New("a metric query must return numbers")
	}
	if err := validateMetric(expr); err != nil {
		return nil, err
	}
	mq.Expr = expr
	return mq, nil
}

func validateMetric(expr promparser.Expr) error {
	var err error
	promparser.Inspect(expr, func(node promparser.Node, _ []promparser.Node) error {
		if err != nil {
			return err
		}
		switch n := node.(type) {
		case *promparser.AggregateExpr:
			seen := map[string]bool{}
			for _, name := range n.Grouping {
				if seen[name] {
					err = fmt.Errorf("duplicate grouping label %q", name)
					break
				}
				seen[name] = true
			}
		case *promparser.VectorSelector:
			if !placeholderRe.MatchString(n.Name) || len(n.LabelMatchers) != 1 {
				err = fmt.Errorf("%s is not a LogQL expression; select logs with a range aggregation such as count_over_time({service_name=\"api\"}[5m])", n.String())
			} else if n.OriginalOffset != 0 || n.Timestamp != nil || n.StartOrEnd != 0 {
				err = errors.New("offset and @ go inside a range aggregation, as in count_over_time({...}[5m] offset 1h)")
			}
		case *promparser.MatrixSelector:
			err = fmt.Errorf("%s is not a LogQL expression", n.String())
		case *promparser.SubqueryExpr:
			err = errors.New("subqueries are not supported in LogQL")
		}
		return err
	})
	return err
}

// hints are what the PromQL around the range aggregations says about their
// series: the structured metadata it names, which then joins a series' labels,
// and for an aggregation summed by some labels, that only those labels matter.
type hints struct {
	referenced map[string]bool
	sumBy      map[int][]string
}

func metricHints(expr promparser.Expr) hints {
	h := hints{referenced: map[string]bool{}, sumBy: map[int][]string{}}
	promparser.Inspect(expr, func(node promparser.Node, path []promparser.Node) error {
		switch n := node.(type) {
		case *promparser.AggregateExpr:
			for _, l := range n.Grouping {
				h.referenced[l] = true
			}
		case *promparser.BinaryExpr:
			if n.VectorMatching != nil {
				for _, l := range n.VectorMatching.MatchingLabels {
					h.referenced[l] = true
				}
				for _, l := range n.VectorMatching.Include {
					h.referenced[l] = true
				}
			}
		case *promparser.Call:
			for i, arg := range n.Args {
				s, ok := arg.(*promparser.StringLiteral)
				if !ok {
					continue
				}
				if n.Func.Name == "label_replace" && i == 3 || n.Func.Name == "label_join" && i >= 3 {
					h.referenced[s.Val] = true
				}
			}
		case *promparser.VectorSelector:
			m := placeholderRe.FindStringSubmatch(n.Name)
			if m == nil {
				return nil
			}
			idx, _ := strconv.Atoi(m[1])
			for i := len(path) - 1; i >= 0; i-- {
				if _, ok := path[i].(*promparser.ParenExpr); ok {
					continue
				}
				if agg, ok := path[i].(*promparser.AggregateExpr); ok && agg.Op == promparser.SUM && !agg.Without {
					h.sumBy[idx] = agg.Grouping
				}
				break
			}
		}
		return nil
	})
	return h
}

type MetricRequest struct {
	TagFilters map[string]string
	ProjectId  uuid.UUID
	Query      *MetricQuery
	// The text of the query, for the positions of warnings.
	Text       string
	Start, End time.Time
	// Step is the evaluation interval of a range query. Zero asks for an instant
	// query at End.
	Step time.Duration
}

type MetricResult struct {
	Value    promparser.Value
	Warnings []string
	Stats    Stats
}

var (
	engineOnce sync.Once
	engine     *promql.Engine
)

const engineMaxSamples = 10_000_000

func getEngine() *promql.Engine {
	engineOnce.Do(func() {
		engine = promql.NewEngine(promql.EngineOpts{
			Parser:     promParser,
			MaxSamples: engineMaxSamples,
			Timeout:    QueryTimeout,
			// A range aggregation's samples sit exactly at the evaluation times, and
			// a step without lines has none, which must not be filled in.
			LookbackDelta: time.Millisecond,
		})
	})
	return engine
}

// RunMetric evaluates a metric query and hands the result to consume, which must
// not keep it: the engine reuses its memory once RunMetric returns.
func RunMetric(ctx context.Context, req MetricRequest, consume func(MetricResult) error) error {
	started := time.Now()
	ctx, cancel := context.WithTimeout(ctx, QueryTimeout)
	defer cancel()
	startMs, endMs, stepMs := req.Start.UnixMilli(), req.End.UnixMilli(), req.Step.Milliseconds()
	if req.Step == 0 {
		startMs = endMs
	}
	if req.Step != 0 && (stepMs < 1 || req.End.Before(req.Start) || req.End.Sub(req.Start) > MaxRange) {
		return badData(errors.New("invalid LogQL time range or step"))
	}
	if stepMs > 0 && (endMs-startMs)/stepMs >= MaxPointsPerSeries {
		return badData(fmt.Errorf("exceeded maximum resolution of %d points per timeseries", MaxPointsPerSeries))
	}
	var times []int64
	for t := startMs; t <= endMs; t += max(stepMs, 1) {
		times = append(times, t)
	}
	ev := &evaluator{filters: req.TagFilters, projectId: req.ProjectId, times: times, hints: metricHints(req.Query.Expr)}
	q := &queryable{series: map[string][]storage.Series{}}
	for i, agg := range req.Query.Aggs {
		series, err := ev.evalRangeAgg(ctx, i, agg)
		if err != nil {
			return storageFailed(ctx, err)
		}
		q.series[placeholder(i)] = series
	}

	opts := promql.NewPrometheusQueryOpts(false, time.Millisecond, nil)
	var qry promql.Query
	var err error
	if req.Step == 0 {
		qry, err = getEngine().NewInstantQuery(ctx, q, opts, req.Query.Expr.String(), time.UnixMilli(endMs))
	} else {
		qry, err = getEngine().NewRangeQuery(ctx, q, opts, req.Query.Expr.String(), time.UnixMilli(startMs), time.UnixMilli(endMs), req.Step)
	}
	if err != nil {
		return badData(err)
	}
	defer qry.Close()
	res := qry.Exec(ctx)
	if res.Err != nil {
		var samples promql.ErrTooManySamples
		var timeout promql.ErrQueryTimeout
		switch {
		case errors.As(res.Err, &samples):
			return &Error{ErrorExecution, res.Err}
		case errors.As(res.Err, &timeout):
			return storageFailed(ctx, context.DeadlineExceeded)
		}
		return storageFailed(ctx, &Error{ErrorExecution, res.Err})
	}
	warnings, _ := res.Warnings.AsStrings(req.Text, 10, 10)
	ev.stats.Duration = time.Since(started)
	return consume(MetricResult{Value: dropPlaceholderNames(res.Value), Warnings: warnings, Stats: ev.stats})
}

// dropPlaceholderNames takes the placeholder name off the series a bare range
// aggregation returns.
func dropPlaceholderNames(v promparser.Value) promparser.Value {
	switch r := v.(type) {
	case promql.Matrix:
		for i := range r {
			r[i].Metric = r[i].Metric.DropMetricName()
		}
	case promql.Vector:
		for i := range r {
			r[i].Metric = r[i].Metric.DropMetricName()
		}
	}
	return v
}

type evaluator struct {
	filters   map[string]string
	projectId uuid.UUID
	// times are the evaluation times in milliseconds.
	times []int64
	hints hints
	stats Stats
	// points counts the samples the range aggregations produced, which the engine
	// would only count once they all exist.
	points     int
	labelBytes uint64
}

func (ev *evaluator) addPoints(n int) error {
	if ev.points += n; ev.points > maxPoints {
		return execution("the range aggregations produce more than %d samples; shorten the range, raise the step or aggregate with sum by (...)", maxPoints)
	}
	return nil
}

type sample struct {
	ts    int64
	value float64
}

type sampleGroups map[labels.Labels][]sample

func (ev *evaluator) evalRangeAgg(ctx context.Context, idx int, agg *RangeAgg) ([]storage.Series, error) {
	after := time.UnixMilli(ev.times[0]).Add(-agg.Offset - agg.Range).UTC()
	until := time.UnixMilli(ev.times[len(ev.times)-1]).Add(-agg.Offset).UTC()
	if !time.Unix(0, after.UnixNano()).Equal(after) || !time.Unix(0, until.UnixNano()).Equal(until) {
		return nil, badData(errors.New("the log window is outside the nanosecond timestamp range"))
	}
	p := planFor(agg.Expr)
	for key, value := range ev.filters {
		// Only service_name can be counted without inspecting the original maps.
		if key == "server_name" && value != "" && value != shared.LogQLUnknownService {
			p.conditions = append(p.conditions, shared.LogQLCondition{Field: shared.LogQLField{Kind: shared.LogQLService}, Values: []string{value}})
		} else {
			p.exact = false
		}
	}
	if err := p.checkBodySearch(until.Sub(after)); err != nil {
		return nil, err
	}
	var step time.Duration
	if len(ev.times) > 1 {
		step = time.Duration(ev.times[1]-ev.times[0]) * time.Millisecond
	}
	if keep, ok := ev.hints.sumBy[idx]; ok && countInSQL && p.exact && agg.Grouping == nil && step <= agg.Range {
		if fields, ok := countFields(agg.Func, keep); ok {
			if series, ok, err := ev.countRangeAgg(ctx, idx, agg, p, keep, fields, after); ok || err != nil {
				return series, err
			}
		}
	}

	sel := shared.LogQLSelect{LogQLFilter: p.filter()}
	sel.ProjectId, sel.After, sel.Until = ev.projectId, after, until
	groups := sampleGroups{}
	var absentTimes []int64
	err := telemetry.LogRecordRepository.StreamLogQL(ctx, sel, func(r *models.LogRecord) error {
		if err := ev.stats.read(r); err != nil {
			return err
		}
		// When the step exceeds the range, lines in the gaps must not
		// contribute series or pipeline errors.
		if step > agg.Range && (r.Timestamp.Sub(after)-1)%step >= agg.Range {
			return nil
		}
		if !matchesTags(r, ev.filters) {
			return nil
		}
		l := recordLabels(r)
		if !l.matches(agg.Expr.Matchers) {
			return nil
		}
		line, keep := agg.Expr.process(r.Timestamp, r.Body, l)
		if !keep {
			return nil
		}
		value := 1.0
		switch {
		case agg.Expr.Unwrap != nil:
			value = agg.Expr.Unwrap.unwrap(l)
			for _, f := range agg.Expr.PostUnwrap {
				if !evalLabelFilter(f.Expr, l) {
					return nil
				}
			}
			l.del(agg.Expr.Unwrap.Label)
		case agg.Func == "bytes_over_time" || agg.Func == "bytes_rate":
			value = float64(len(line))
		}
		if l.hasErr() {
			return pipelineError(l)
		}
		ts := r.Timestamp.UnixNano()
		if agg.Func == "absent_over_time" {
			absentTimes = append(absentTimes, ts)
			return nil
		}
		lbls := ev.seriesLabels(idx, agg, l)
		return ev.addSample(groups, lbls, sample{ts, value})
	})
	if err != nil {
		return nil, err
	}
	if agg.Func == "absent_over_time" {
		return ev.absent(idx, agg, absentTimes)
	}
	return ev.evaluateGroups(ctx, idx, agg, groups)
}

func (ev *evaluator) addSample(groups sampleGroups, lbls labels.Labels, point sample) error {
	points := groups[lbls]
	if points == nil {
		if len(groups) >= maxSeries {
			return execution("the range aggregation produces more than %d series; aggregate it with sum by (service_name)", maxSeries)
		}
		// All range aggregations remain live until PromQL finishes.
		ev.labelBytes += lbls.ByteSize()
		if ev.labelBytes > uint64(maxResultBytes) {
			return execution("metric labels exceed the query budget; aggregate with sum by (service_name) or drop unused labels")
		}
	}
	groups[lbls] = append(points, point)
	return nil
}

func (ev *evaluator) evaluateGroups(ctx context.Context, idx int, agg *RangeAgg, groups sampleGroups) ([]storage.Series, error) {
	out := make([]storage.Series, 0, len(groups))
	for lbls, samples := range groups {
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		sort.Slice(samples, func(i, j int) bool { return samples[i].ts < samples[j].ts })
		points := ev.windows(ctx, agg, samples)
		if err := ev.addPoints(len(points)); err != nil {
			return nil, err
		}
		if len(points) > 0 {
			out = append(out, newSeries(withName(lbls, idx), points))
		}
	}
	return out, ctx.Err()
}

// seriesLabels are the labels a line's sample is grouped under: the range
// aggregation's own grouping, else the labels a sum around it keeps, else the
// stream and parsed labels and the structured metadata the query names.
func (ev *evaluator) seriesLabels(idx int, agg *RangeAgg, l *lineLabels) labels.Labels {
	if g := agg.Grouping; g != nil && !g.Without {
		return pick(l, g.Labels)
	}
	if keep, ok := ev.hints.sumBy[idx]; ok && agg.Grouping == nil && additive(agg) {
		return pick(l, keep)
	}
	return l.labelsOf(func(name string, e entry) bool {
		if agg.Grouping != nil && slices.Contains(agg.Grouping.Labels, name) {
			return false
		}
		return e.cat != catMeta || ev.hints.referenced[name]
	})
}

func pick(l *lineLabels, names []string) labels.Labels {
	b := labels.NewScratchBuilder(len(names))
	for _, name := range names {
		if v := l.get(name); v != "" {
			b.Add(name, v)
		}
	}
	b.Sort()
	return b.Labels()
}

// additive reports whether a range aggregation of a group of series is the
// aggregation of their sum, so that only a sum's labels need telling apart.
func additive(agg *RangeAgg) bool {
	switch agg.Func {
	case "count_over_time", "rate", "bytes_over_time", "bytes_rate", "sum_over_time":
		return true
	}
	return false
}

func pipelineError(l *lineLabels) error {
	msg := fmt.Sprintf("pipeline error: '%s'", l.get(LabelError))
	if d := l.get(LabelErrorDetails); d != "" {
		msg += fmt.Sprintf(" (%s)", d)
	}
	return execution("%s for series: '%s'. Use a label filter to skip this error, as in | __error__=\"\"", msg, l.ofCategory(catStream).String())
}

func withName(lbls labels.Labels, idx int) labels.Labels {
	b := labels.NewBuilder(lbls)
	b.Set(model.MetricNameLabel, placeholder(idx))
	return b.Labels()
}

// windows evaluates a range aggregation over one series' samples, sorted by
// time, at every evaluation time whose window holds any.
func (ev *evaluator) windows(ctx context.Context, agg *RangeAgg, samples []sample) []promql.FPoint {
	rangeNs, offsetNs := agg.Range.Nanoseconds(), agg.Offset.Nanoseconds()
	seconds := agg.Range.Seconds()
	var stats windowStats
	var ranks *windowRanks
	if agg.Func == "quantile_over_time" {
		ranks = newWindowRanks(samples)
	}
	var points []promql.FPoint
	lo, hi := 0, 0
	first := sort.Search(len(ev.times), func(i int) bool { return ev.times[i]*int64(time.Millisecond)-offsetNs >= samples[0].ts })
	for _, t := range ev.times[first:] {
		if ctx.Err() != nil {
			return nil
		}
		end := t*int64(time.Millisecond) - offsetNs
		start := end - rangeNs
		for lo < len(samples) && samples[lo].ts <= start {
			lo++
		}
		if hi < lo {
			hi = lo
		}
		for hi < len(samples) && samples[hi].ts <= end {
			hi++
		}
		if lo == len(samples) {
			break
		}
		if hi <= lo {
			continue
		}
		var v float64
		switch agg.Func {
		case "first_over_time":
			v = samples[lo].value
		case "last_over_time":
			v = samples[hi-1].value
		case "quantile_over_time":
			v = ranks.quantile(samples, lo, hi, agg.Param)
		default:
			w := stats.get(samples, lo, hi, 1)
			switch agg.Func {
			case "min_over_time":
				v = w.min
			case "max_over_time":
				v = w.max
			case "avg_over_time":
				v = w.mean
			case "stdvar_over_time":
				v = w.variance
			case "stddev_over_time":
				v = math.Sqrt(w.variance)
			case "rate", "bytes_rate":
				v = w.sum / seconds
			default:
				v = w.sum
			}
		}
		points = append(points, promql.FPoint{T: t, F: v})
	}
	return points
}

// absent answers 1 at every evaluation time whose window has no line, labelled
// with the selector's equality matchers, as Loki does.
func (ev *evaluator) absent(idx int, agg *RangeAgg, times []int64) ([]storage.Series, error) {
	sort.Slice(times, func(i, j int) bool { return times[i] < times[j] })
	rangeNs, offsetNs := agg.Range.Nanoseconds(), agg.Offset.Nanoseconds()
	var points []promql.FPoint
	lo := 0
	for _, t := range ev.times {
		end := t*int64(time.Millisecond) - offsetNs
		for lo < len(times) && times[lo] <= end-rangeNs {
			lo++
		}
		if lo >= len(times) || times[lo] > end {
			points = append(points, promql.FPoint{T: t, F: 1})
		}
	}
	if len(points) == 0 {
		return nil, nil
	}
	if err := ev.addPoints(len(points)); err != nil {
		return nil, err
	}
	matched := map[string]string{}
	for _, m := range agg.Expr.Matchers {
		if m.Type == labels.MatchEqual && m.Value != "" {
			matched[m.Name] = m.Value
		}
	}
	return []storage.Series{newSeries(withName(labels.FromMap(matched), idx), points)}, nil
}

// countFields maps the labels a sum keeps to the SQL fields they are read from,
// for a range aggregation that only counts lines or their bytes.
func countFields(fn string, keep []string) ([]shared.LogQLField, bool) {
	switch fn {
	case "count_over_time", "rate", "bytes_over_time", "bytes_rate":
	default:
		return nil, false
	}
	// Stream wide grouping keys so SQL does not materialize them for every input row.
	if len(keep) > 8 {
		return nil, false
	}
	fields := make([]shared.LogQLField, len(keep))
	for i, name := range keep {
		f, ok := sqlField(name)
		if !ok {
			return nil, false
		}
		fields[i] = f
	}
	return fields, true
}

// countRangeAgg evaluates a counting range aggregation that SQL selects exactly
// from line counts per bucket. The buckets are as wide as the largest duration
// both the range and the step are multiples of, so every window is a run of
// whole buckets. It answers false when that takes too many buckets.
func (ev *evaluator) countRangeAgg(ctx context.Context, idx int, agg *RangeAgg, p plan, keep []string, fields []shared.LogQLField, origin time.Time) ([]storage.Series, bool, error) {
	rangeNs, offsetNs := agg.Range.Nanoseconds(), agg.Offset.Nanoseconds()
	countsBytes := agg.Func == "bytes_over_time" || agg.Func == "bytes_rate"
	bucket := rangeNs
	if len(ev.times) > 1 {
		bucket = gcd(rangeNs, (ev.times[1]-ev.times[0])*int64(time.Millisecond))
	}
	lastNs := ev.times[len(ev.times)-1]*int64(time.Millisecond) - offsetNs
	q := shared.LogQLCount{
		LogQLFilter: p.filter(), Origin: origin, BucketNs: bucket, GroupBy: fields,
		InputLimit: maxLinesRead - int(ev.stats.LinesRead) + 1, Limit: maxCountCells + 1, MaxGroupBytes: maxResultBytes,
	}
	q.ProjectId, q.After, q.Until = ev.projectId, origin, time.Unix(0, lastNs).UTC()
	rows, err := telemetry.LogRecordRepository.CountLogQL(ctx, q)
	if errors.Is(err, shared.ErrLogQLGroupBytes) || len(rows) > maxCountCells {
		return nil, false, nil
	}
	if err != nil {
		return nil, true, err
	}

	// A nonempty bucket contributes one weighted sample at its right edge.
	// Reuse the streaming evaluator so sparse groups need no empty buckets.
	groups := sampleGroups{}
	for _, row := range rows {
		if err := ev.stats.add(row.Count, row.Bytes); err != nil {
			return nil, true, err
		}
		b := labels.NewScratchBuilder(len(keep))
		for i, name := range keep {
			if v := countLabelValue(fields[i], row.Values[i]); v != "" {
				b.Add(name, v)
			}
		}
		b.Sort()
		value := row.Count
		if countsBytes {
			value = row.Bytes
		}
		if err := ev.addSample(groups, b.Labels(), sample{origin.UnixNano() + row.Bucket*bucket, float64(value)}); err != nil {
			return nil, true, err
		}
	}
	series, err := ev.evaluateGroups(ctx, idx, agg, groups)
	return series, true, err
}

// countLabelValue is the label a SQL group value stands for.
func countLabelValue(f shared.LogQLField, v string) string {
	if f.Kind == shared.LogQLService && v == "" {
		return shared.LogQLUnknownService
	}
	if f.Kind == shared.LogQLLevel {
		code, err := strconv.Atoi(v)
		if err != nil || code < 0 || code >= len(shared.LogQLLevelNames) {
			return shared.LogQLLevelNames[shared.LogLevelUnknown]
		}
		return shared.LogQLLevelNames[code]
	}
	return v
}

func gcd(a, b int64) int64 {
	for b != 0 {
		a, b = b, a%b
	}
	return a
}

func newSeries(lbls labels.Labels, points []promql.FPoint) storage.Series {
	return promql.NewStorageSeries(promql.Series{Metric: lbls, Floats: points})
}

// queryable hands the Prometheus engine the series of the range aggregations.
type queryable struct {
	series map[string][]storage.Series
}

func (q *queryable) Querier(int64, int64) (storage.Querier, error) { return q, nil }

func (q *queryable) Select(_ context.Context, sortSeries bool, _ *storage.SelectHints, matchers ...*labels.Matcher) storage.SeriesSet {
	var name string
	for _, m := range matchers {
		if m.Name == model.MetricNameLabel {
			name = m.Value
		}
	}
	series := q.series[name]
	if sortSeries {
		sort.Slice(series, func(i, j int) bool { return labels.Compare(series[i].Labels(), series[j].Labels()) < 0 })
	}
	return &seriesSet{series: series, i: -1}
}

func (q *queryable) LabelValues(context.Context, string, *storage.LabelHints, ...*labels.Matcher) ([]string, annotations.Annotations, error) {
	return nil, nil, nil
}

func (q *queryable) LabelNames(context.Context, *storage.LabelHints, ...*labels.Matcher) ([]string, annotations.Annotations, error) {
	return nil, nil, nil
}

func (q *queryable) Close() error { return nil }

type seriesSet struct {
	series []storage.Series
	i      int
}

func (s *seriesSet) Next() bool                        { s.i++; return s.i < len(s.series) }
func (s *seriesSet) At() storage.Series                { return s.series[s.i] }
func (s *seriesSet) Err() error                        { return nil }
func (s *seriesSet) Warnings() annotations.Annotations { return nil }
