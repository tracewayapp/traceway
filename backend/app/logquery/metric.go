package logquery

import (
	"context"
	"errors"
	"fmt"
	"math"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/google/uuid"
	"github.com/prometheus/common/model"
	"github.com/prometheus/prometheus/model/histogram"
	"github.com/prometheus/prometheus/model/labels"
	"github.com/prometheus/prometheus/promql"
	promparser "github.com/prometheus/prometheus/promql/parser"
	"github.com/prometheus/prometheus/storage"
	"github.com/prometheus/prometheus/tsdb/chunkenc"
	"github.com/prometheus/prometheus/tsdb/chunks"
	"github.com/prometheus/prometheus/util/annotations"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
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

func parseMetric(query string, tokens []token) (*MetricQuery, error) {
	mq := &MetricQuery{}
	var rewritten strings.Builder
	last := 0
	for i := 0; i < len(tokens); i++ {
		t := tokens[i]
		if t.is("{") {
			return nil, errAt(t.pos, "a stream selector can only appear in a log query or inside a range aggregation such as count_over_time({...}[5m])")
		}
		if t.kind != tokIdent || !tokens[i+1].is("(") {
			continue
		}
		if _, ok := rangeFuncs[t.text]; !ok {
			continue
		}
		p := &parser{input: query, tokens: tokens, i: i + 1}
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
	ProjectId uuid.UUID
	Query     *MetricQuery
	// The text of the query, for the positions of warnings.
	Text       string
	Start, End time.Time
	// Step is the evaluation interval of a range query. Zero asks for an instant
	// query at End.
	Step  time.Duration
	Store Store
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
	store := req.Store
	if store == nil {
		store = DefaultStore
	}
	startMs, endMs, stepMs := req.Start.UnixMilli(), req.End.UnixMilli(), req.Step.Milliseconds()
	if req.Step == 0 {
		startMs = endMs
	}
	var times []int64
	for t := startMs; t <= endMs; t += max(stepMs, 1) {
		times = append(times, t)
		if stepMs == 0 {
			break
		}
	}
	ev := &evaluator{projectId: req.ProjectId, store: store, times: times, hints: metricHints(req.Query.Expr)}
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
		qry, err = getEngine().NewInstantQuery(ctx, q, opts, req.Query.Expr.String(), req.End)
	} else {
		qry, err = getEngine().NewRangeQuery(ctx, q, opts, req.Query.Expr.String(), req.Start, req.End, req.Step)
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
	projectId uuid.UUID
	store     Store
	// times are the evaluation times in milliseconds.
	times []int64
	hints hints
	stats Stats
	// points counts the samples the range aggregations produced, which the engine
	// would only count once they all exist.
	points int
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

type aggSeries struct {
	labels  labels.Labels
	samples []sample
}

func (ev *evaluator) evalRangeAgg(ctx context.Context, idx int, agg *RangeAgg) ([]storage.Series, error) {
	rangeNs, offsetNs := agg.Range.Nanoseconds(), agg.Offset.Nanoseconds()
	after := time.Unix(0, ev.times[0]*int64(time.Millisecond)-offsetNs-rangeNs).UTC()
	until := time.Unix(0, ev.times[len(ev.times)-1]*int64(time.Millisecond)-offsetNs).UTC()
	p := planFor(agg.Expr)
	if keep, ok := ev.hints.sumBy[idx]; ok && countInSQL && p.exact && agg.Grouping == nil {
		if fields, ok := countFields(agg.Func, keep); ok {
			if series, ok, err := ev.countRangeAgg(ctx, idx, agg, p, keep, fields, after); ok || err != nil {
				return series, err
			}
		}
	}

	sel := shared.LogQLSelect{LogQLFilter: p.filter()}
	sel.ProjectId, sel.After, sel.Until = ev.projectId, after, until
	byKey := map[uint64][]*aggSeries{}
	var all []*aggSeries
	var absentTimes []int64
	err := ev.store.StreamLogs(ctx, sel, func(r *models.LogRecord) error {
		if err := ev.stats.read(r); err != nil {
			return err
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
			value, _ = agg.Expr.Unwrap.unwrap(l)
			for _, f := range agg.Expr.PostUnwrap {
				if !evalLabelFilter(f.Expr, l) {
					return nil
				}
			}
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
		h := lbls.Hash()
		var s *aggSeries
		for _, candidate := range byKey[h] {
			if labels.Equal(candidate.labels, lbls) {
				s = candidate
				break
			}
		}
		if s == nil {
			if len(all) >= maxSeries {
				return execution("the range aggregation %s produces more than %d series; aggregate it, as in sum by (service_name) (...)", agg.Func, maxSeries)
			}
			s = &aggSeries{labels: lbls}
			byKey[h] = append(byKey[h], s)
			all = append(all, s)
		}
		s.samples = append(s.samples, sample{ts, value})
		return nil
	})
	if err != nil {
		return nil, err
	}
	if agg.Func == "absent_over_time" {
		return ev.absent(idx, agg, absentTimes), nil
	}
	out := make([]storage.Series, 0, len(all))
	for _, s := range all {
		sort.Slice(s.samples, func(i, j int) bool { return s.samples[i].ts < s.samples[j].ts })
		points := ev.windows(ctx, agg, s.samples)
		if err := ev.addPoints(len(points)); err != nil {
			return nil, err
		}
		if len(points) > 0 {
			out = append(out, newSeries(withName(s.labels, idx), points))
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
		if agg.Grouping != nil && contains(agg.Grouping.Labels, name) {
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

func contains(list []string, s string) bool {
	for _, v := range list {
		if v == s {
			return true
		}
	}
	return false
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
	prefix := make([]float64, len(samples)+1)
	for i, s := range samples {
		prefix[i+1] = prefix[i] + s.value
	}
	var points []promql.FPoint
	lo, hi := 0, 0
	for n, t := range ev.times {
		if n%1024 == 0 && ctx.Err() != nil {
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
		if hi <= lo {
			continue
		}
		window := samples[lo:hi]
		count := float64(len(window))
		sum := prefix[hi] - prefix[lo]
		var v float64
		switch agg.Func {
		case "count_over_time":
			v = count
		case "rate":
			if agg.Expr.Unwrap != nil {
				v = sum / seconds
			} else {
				v = count / seconds
			}
		case "bytes_over_time", "sum_over_time":
			v = sum
		case "bytes_rate":
			v = sum / seconds
		case "avg_over_time":
			v = sum / count
		case "min_over_time":
			v = window[0].value
			for _, s := range window[1:] {
				v = math.Min(v, s.value)
			}
		case "max_over_time":
			v = window[0].value
			for _, s := range window[1:] {
				v = math.Max(v, s.value)
			}
		case "first_over_time":
			v = window[0].value
		case "last_over_time":
			v = window[len(window)-1].value
		case "stdvar_over_time", "stddev_over_time":
			var mean, m2 float64
			for i, s := range window {
				delta := s.value - mean
				mean += delta / float64(i+1)
				m2 += delta * (s.value - mean)
			}
			v = m2 / count
			if agg.Func == "stddev_over_time" {
				v = math.Sqrt(v)
			}
		case "quantile_over_time":
			values := make([]float64, len(window))
			for i, s := range window {
				values[i] = s.value
			}
			v = quantile(agg.Param, values)
		}
		points = append(points, promql.FPoint{T: t, F: v})
	}
	return points
}

// quantile is Prometheus' quantile of a sample: linear interpolation between the
// closest ranks.
func quantile(q float64, values []float64) float64 {
	sort.Float64s(values)
	n := float64(len(values))
	rank := q * (n - 1)
	lower := math.Max(0, math.Floor(rank))
	upper := math.Min(n-1, lower+1)
	weight := rank - math.Floor(rank)
	return values[int(lower)]*(1-weight) + values[int(upper)]*weight
}

// absent answers 1 at every evaluation time whose window has no line, labelled
// with the selector's equality matchers, as Loki does.
func (ev *evaluator) absent(idx int, agg *RangeAgg, times []int64) []storage.Series {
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
		return nil
	}
	b := labels.NewScratchBuilder(len(agg.Expr.Matchers))
	for _, m := range agg.Expr.Matchers {
		if m.Type == labels.MatchEqual {
			b.Add(m.Name, m.Value)
		}
	}
	b.Sort()
	return []storage.Series{newSeries(withName(b.Labels(), idx), points)}
}

// countFields maps the labels a sum keeps to the SQL fields they are read from,
// for a range aggregation that only counts lines or their bytes.
func countFields(fn string, keep []string) ([]shared.LogQLField, bool) {
	switch fn {
	case "count_over_time", "rate", "bytes_over_time", "bytes_rate":
	default:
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
	originNs := origin.UnixNano()
	lastNs := ev.times[len(ev.times)-1]*int64(time.Millisecond) - offsetNs
	buckets := (lastNs - originNs) / bucket
	if buckets > int64(maxCountCells) {
		return nil, false, nil
	}
	q := shared.LogQLCount{LogQLFilter: p.filter(), Origin: origin, BucketNs: bucket, GroupBy: fields}
	q.ProjectId, q.After, q.Until = ev.projectId, origin, time.Unix(0, lastNs).UTC()
	rows, err := ev.store.CountLogs(ctx, q)
	if err != nil {
		return nil, true, err
	}
	type group struct {
		labels       labels.Labels
		count, bytes []float64
	}
	groups := map[string]*group{}
	var order []*group
	for _, row := range rows {
		ev.stats.LinesRead += row.Count
		ev.stats.BytesRead += row.Bytes
		if row.Bucket < 1 || row.Bucket > buckets {
			continue
		}
		key := strings.Join(row.Values, "\xff")
		gr := groups[key]
		if gr == nil {
			if int64(len(groups)+1)*buckets > int64(maxCountCells) {
				return nil, false, nil
			}
			b := labels.NewScratchBuilder(len(keep))
			for i, name := range keep {
				if v := countLabelValue(fields[i], row.Values[i]); v != "" {
					b.Add(name, v)
				}
			}
			b.Sort()
			gr = &group{labels: b.Labels(), count: make([]float64, buckets+1)}
			if countsBytes {
				gr.bytes = make([]float64, buckets+1)
			}
			groups[key] = gr
			order = append(order, gr)
		}
		gr.count[row.Bucket] += float64(row.Count)
		if countsBytes {
			gr.bytes[row.Bucket] += float64(row.Bytes)
		}
	}
	// Two SQL groups can carry the same labels, as an empty attribute and none.
	merged := map[uint64]*group{}
	var out []storage.Series
	var final []*group
	for _, gr := range order {
		if prev, ok := merged[gr.labels.Hash()]; ok && labels.Equal(prev.labels, gr.labels) {
			for i := range gr.count {
				prev.count[i] += gr.count[i]
				if countsBytes {
					prev.bytes[i] += gr.bytes[i]
				}
			}
			continue
		}
		merged[gr.labels.Hash()] = gr
		final = append(final, gr)
	}
	seconds := agg.Range.Seconds()
	for _, gr := range final {
		for i := int64(1); i <= buckets; i++ {
			gr.count[i] += gr.count[i-1]
			if countsBytes {
				gr.bytes[i] += gr.bytes[i-1]
			}
		}
		var points []promql.FPoint
		for _, t := range ev.times {
			end := (t*int64(time.Millisecond) - offsetNs - originNs) / bucket
			start := end - rangeNs/bucket
			count := gr.count[end] - gr.count[max(start, 0)]
			if count == 0 {
				continue
			}
			var v float64
			switch agg.Func {
			case "count_over_time":
				v = count
			case "rate":
				v = count / seconds
			case "bytes_over_time":
				v = gr.bytes[end] - gr.bytes[max(start, 0)]
			case "bytes_rate":
				v = (gr.bytes[end] - gr.bytes[max(start, 0)]) / seconds
			}
			points = append(points, promql.FPoint{T: t, F: v})
		}
		if err := ev.addPoints(len(points)); err != nil {
			return nil, true, err
		}
		if len(points) > 0 {
			out = append(out, newSeries(withName(gr.labels, idx), points))
		}
	}
	return out, true, ctx.Err()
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
	return &pointSeries{labels: lbls, points: points}
}

type pointSeries struct {
	labels labels.Labels
	points []promql.FPoint
}

func (s *pointSeries) Labels() labels.Labels { return s.labels }

// Iterator walks the points with Prometheus' list iterator.
func (s *pointSeries) Iterator(chunkenc.Iterator) chunkenc.Iterator {
	return storage.NewListSeriesIterator(fpoints(s.points))
}

type fpoints []promql.FPoint

func (s fpoints) Get(i int) chunks.Sample { return fpoint{&s[i]} }
func (s fpoints) Len() int                { return len(s) }

type fpoint struct{ p *promql.FPoint }

func (s fpoint) T() int64                      { return s.p.T }
func (s fpoint) ST() int64                     { return 0 }
func (s fpoint) F() float64                    { return s.p.F }
func (s fpoint) H() *histogram.Histogram       { return nil }
func (s fpoint) FH() *histogram.FloatHistogram { return nil }
func (s fpoint) Type() chunkenc.ValueType      { return chunkenc.ValFloat }
func (s fpoint) Copy() chunks.Sample           { c := *s.p; return fpoint{&c} }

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
