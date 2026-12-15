package tracequery

import (
	"context"
	"errors"
	"fmt"
	"maps"
	"math"
	"slices"
	"strconv"
	"strings"
	"time"

	"github.com/google/uuid"
	"github.com/prometheus/prometheus/model/labels"
	"github.com/prometheus/prometheus/promql"
	promparser "github.com/prometheus/prometheus/promql/parser"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
)

// MetricsRequest evaluates a metrics query. A range query has a sample at Start
// and every Step after it up to End; an instant query (zero Step) one at End.
// Each sample counts the spans that started in the Step before it, or for an
// instant query from Start to End.
type MetricsRequest struct {
	ProjectId  uuid.UUID
	Query      *Query
	Start, End time.Time
	Step       time.Duration
	// Exemplars bounds the exemplars of the result; zero leaves them out.
	Exemplars int
	// MaxSeries may lower the server limit. Zero keeps the default.
	MaxSeries int
	// Sparse leaves unobserved buckets absent for the SLO missing-data policy.
	Sparse bool
}

type Label struct {
	Key   string
	Value Value
}

type Sample struct {
	T time.Time
	V float64
}

type Series struct {
	Labels    []Label
	Samples   []Sample
	Exemplars []Exemplar
}

// Exemplar is a span behind a sample: for a function of an attribute the one
// with the largest value, else the longest, with its duration in seconds.
type Exemplar struct {
	TraceID string
	SpanID  string
	bucket  int64
	T       time.Time
	V       float64
}

type MetricsResult struct {
	Step    time.Duration
	Series  []Series
	Instant bool
	Stats   Stats
}

// The label a quantile and a histogram bucket are told apart by, as in Tempo.
const (
	quantileLabel = "p"
	bucketLabel   = "__bucket"
)

type cell struct {
	count                 int64
	sum, mean, minV, maxV float64
	values                []float64
	hasValue              bool
	exemplar              *Exemplar
}

type seriesAcc struct {
	labels []Label
	cells  map[int]*cell
}

const maxLabelBytes = 32 << 20

var maxMetricPoints = 1_000_000

type metricStore struct {
	series                                  map[string]*seriesAcc
	points, fanout, labelBytes, seriesLimit int
}

// Reserve the full grid, including quantile fanout, before allocating cells.
// Zero filling and ranking both run before any result truncation.
func (m *metricStore) cell(labels []Label, k int) (*cell, error) {
	key := labelsKey(labels)
	acc := m.series[key]
	if acc == nil {
		count := (len(m.series) + 1) * m.fanout
		limit := maxSeries
		if m.seriesLimit > 0 {
			limit = min(limit, m.seriesLimit)
		}
		if count > limit {
			return nil, execution("the query produced more than %d series; group by fewer attributes", limit)
		}
		if count > maxMetricPoints/m.points {
			return nil, execution("the query exceeds %d total points; increase the step or group by fewer attributes", maxMetricPoints)
		}
		m.labelBytes += len(key) * m.fanout
		if m.labelBytes > maxLabelBytes {
			return nil, execution("metric labels exceed %d bytes", maxLabelBytes)
		}
		acc = &seriesAcc{labels: labels, cells: map[int]*cell{}}
		m.series[key] = acc
	}
	if acc.cells[k] == nil {
		acc.cells[k] = &cell{}
	}
	return acc.cells[k], nil
}

// Metrics evaluates a metrics query.
func Metrics(ctx context.Context, req MetricsRequest) (*MetricsResult, error) {
	m := req.Query.Metrics
	if m == nil {
		return nil, badData(errors.New("the query has no metrics function such as rate() or count_over_time()"))
	}
	if err := validateRange(req.Start, req.End); err != nil {
		return nil, err
	}
	if req.Step > MaxRange || req.Step < 0 {
		return nil, badData(fmt.Errorf("step must be between zero and %s", MaxRange))
	}
	instant := req.Step == 0
	points := 1
	readAfter := req.Start
	if !instant {
		steps := req.End.Sub(req.Start) / req.Step
		if steps >= MaxPointsPerSeries {
			return nil, badData(fmt.Errorf("exceeded maximum resolution of %d points per series; increase the step", MaxPointsPerSeries))
		}
		points = int(steps) + 1
		readAfter = req.Start.Add(-req.Step)
	}
	ctx, cancel := context.WithTimeout(ctx, QueryTimeout)
	defer cancel()

	startNs, endNs, afterNs := req.Start.UnixNano(), req.End.UnixNano(), readAfter.UnixNano()
	stepNs := int64(req.Step)
	bucketOf := func(ts int64) (int, bool) {
		if ts <= afterNs || ts > endNs {
			return 0, false
		}
		if instant {
			return 0, true
		}
		d := ts - startNs
		k := -floorDiv(-d, stepNs)
		return int(k), k < int64(points)
	}

	store := &metricStore{
		series: map[string]*seriesAcc{}, points: points,
		fanout: max(1, len(m.Quantiles)), seriesLimit: req.MaxSeries,
	}
	add := func(labels []Label, k int, v float64, hasValue bool, s *Span) error {
		c, err := store.cell(labels, k)
		if err != nil {
			return err
		}
		c.count++
		if req.Exemplars > 0 {
			ev := v
			if !hasValue {
				ev = time.Duration(s.Duration()).Seconds()
			}
			if c.exemplar == nil || ev > c.exemplar.V {
				c.exemplar = &Exemplar{TraceID: s.trace.ID, SpanID: s.ID, T: time.Unix(0, int64(s.Start())).UTC(), V: ev}
			}
		}
		if hasValue {
			if !c.hasValue || v < c.minV {
				c.minV = v
			}
			if !c.hasValue || v > c.maxV {
				c.maxV = v
			}
			c.hasValue = true
			switch m.Fn {
			case "sum_over_time":
				c.sum += v
			case "avg_over_time":
				// Neither the sum nor, for opposite signs, the difference
				// is guaranteed to fit even when the mean is finite.
				n := float64(c.count)
				if math.Signbit(v) != math.Signbit(c.mean) {
					c.mean = c.mean - c.mean/n + v/n
				} else {
					c.mean += (v - c.mean) / n
				}
			case "quantile_over_time":
				c.values = append(c.values, v)
			}
		}
		return nil
	}

	cmp := newComparison(m, store)
	observe := func(s *Span) error {
		k, ok := bucketOf(int64(s.Start()))
		if !ok {
			return nil
		}
		if cmp != nil {
			return cmp.observe(ctx, s, k)
		}
		var labels []Label
		for _, a := range m.By {
			labels = append(labels, Label{Key: a.Text, Value: a.Value(s)})
		}
		switch m.Fn {
		case "rate", "count_over_time":
			return add(labels, k, 0, false, s)
		}
		v, ok := m.Attr.Value(s).Number()
		if !ok || math.IsNaN(v) || math.IsInf(v, 0) {
			return nil
		}
		if m.Fn == "histogram_over_time" {
			labels = append(labels, Label{Key: bucketLabel, Value: Float(histogramBucket(v))})
		}
		return add(labels, k, v, true, s)
	}

	result := &MetricsResult{Instant: instant, Step: req.Step}
	sel := shared.TraceQLSelect{
		ProjectId: req.ProjectId, After: readAfter, Until: req.End, Where: req.Query.predicate(),
		WholeTraces: !req.Query.spanLocal(), Margin: traceMargin,
	}
	err := streamTraces(ctx, sel, &result.Stats, req.Query.filters, func(t *Trace) error {
		var spans []*Span
		for _, set := range req.Query.Pipeline.eval(ctx, []Spanset{{Spans: t.Spans}}) {
			spans = append(spans, set.Spans...)
		}
		seen := map[int]bool{}
		for _, s := range spans {
			if err := ctx.Err(); err != nil {
				return err
			}
			if seen[s.order] {
				continue
			}
			seen[s.order] = true
			if err := observe(s); err != nil {
				return err
			}
		}
		return nil
	})
	if err != nil {
		return nil, err
	}

	stepSeconds := req.Step.Seconds()
	if instant {
		stepSeconds = req.End.Sub(req.Start).Seconds()
	}
	timeOf := func(k int) time.Time {
		if instant {
			return req.End
		}
		return req.Start.Add(time.Duration(k) * req.Step)
	}
	var out []Series
	emit := func(labels []Label, cells map[int]*cell, value func(*cell) (float64, bool), fill bool) {
		s := Series{Labels: labels}
		for k := 0; k < points; k++ {
			if k%256 == 0 && ctx.Err() != nil {
				return
			}
			c := cells[k]
			if c == nil {
				if fill && !req.Sparse {
					s.Samples = append(s.Samples, Sample{T: timeOf(k), V: 0})
				}
				continue
			}
			// JSON holds no NaN or infinity.
			if v, ok := value(c); ok && !math.IsNaN(v) && !math.IsInf(v, 0) {
				s.Samples = append(s.Samples, Sample{T: timeOf(k), V: v})
				if c.exemplar != nil && !math.IsNaN(c.exemplar.V) && !math.IsInf(c.exemplar.V, 0) {
					e := *c.exemplar
					e.bucket = timeOf(k).UnixNano()
					s.Exemplars = append(s.Exemplars, e)
				}
			}
		}
		if len(s.Samples) > 0 {
			out = append(out, s)
		}
	}
	series := store.series
	if cmp != nil {
		series = cmp.series()
	}
	for _, key := range slices.Sorted(maps.Keys(series)) {
		acc := series[key]
		if err := ctx.Err(); err != nil {
			return nil, storageFailed(ctx, err)
		}
		labels := acc.labels
		if len(labels) == 0 && m.Fn != "quantile_over_time" && m.Fn != "compare" {
			labels = []Label{{Key: "__name__", Value: String(m.Fn)}}
		}
		switch m.Fn {
		case "rate":
			emit(labels, acc.cells, func(c *cell) (float64, bool) {
				if stepSeconds <= 0 {
					return 0, false
				}
				return float64(c.count) / stepSeconds, true
			}, true)
		case "count_over_time", "histogram_over_time", "compare":
			emit(labels, acc.cells, func(c *cell) (float64, bool) { return float64(c.count), true }, true)
		case "min_over_time":
			emit(labels, acc.cells, func(c *cell) (float64, bool) { return c.minV, c.hasValue }, false)
		case "max_over_time":
			emit(labels, acc.cells, func(c *cell) (float64, bool) { return c.maxV, c.hasValue }, false)
		case "sum_over_time":
			emit(labels, acc.cells, func(c *cell) (float64, bool) { return c.sum, c.hasValue }, false)
		case "avg_over_time":
			emit(labels, acc.cells, func(c *cell) (float64, bool) { return c.mean, c.hasValue }, false)
		case "quantile_over_time":
			for _, c := range acc.cells {
				if err := ctx.Err(); err != nil {
					return nil, storageFailed(ctx, err)
				}
				slices.Sort(c.values)
			}
			for _, q := range m.Quantiles {
				if err := ctx.Err(); err != nil {
					return nil, storageFailed(ctx, err)
				}
				qLabels := append(slices.Clone(acc.labels), Label{Key: quantileLabel, Value: Float(q)})
				emit(qLabels, acc.cells, func(c *cell) (float64, bool) {
					if len(c.values) == 0 {
						return 0, false
					}
					return sortedQuantile(c.values, q), true
				}, false)
			}
		}
	}
	if req.Query.second != nil {
		out = applySecondStage(ctx, *req.Query.second, out)
	}
	if err := ctx.Err(); err != nil {
		return nil, storageFailed(ctx, err)
	}
	thinExemplars(out, req.Exemplars)
	result.Series = out
	return result, nil
}

func floorDiv(a, b int64) int64 {
	q := a / b
	if (a%b != 0) && ((a < 0) != (b < 0)) {
		q--
	}
	return q
}

// histogramBucket is the upper bound of the power-of-two bucket a value falls
// in, as Tempo's histogram_over_time buckets it.
func histogramBucket(v float64) float64 {
	if v <= 0 {
		return 0
	}
	fraction, exponent := math.Frexp(v)
	if fraction == 0.5 {
		return v
	}
	return math.Ldexp(1, exponent)
}

// quantile interpolates linearly between the closest ranks, as Prometheus'
// quantile_over_time does.
func quantile(values []float64, q float64) float64 {
	slices.Sort(values)
	return sortedQuantile(values, q)
}

func sortedQuantile(values []float64, q float64) float64 {
	rank := q * float64(len(values)-1)
	lower := math.Floor(rank)
	upper := math.Ceil(rank)
	if lower == upper {
		return values[int(lower)]
	}
	return values[int(lower)]*(upper-rank) + values[int(upper)]*(rank-lower)
}

func labelsKey(labels []Label) string {
	var b strings.Builder
	for _, l := range labels {
		b.WriteString(strconv.Quote(l.Key))
		b.WriteByte('=')
		b.WriteString(strconv.Quote(l.Value.key()))
		b.WriteByte(',')
	}
	return b.String()
}

// applySecondStage keeps, at each sample time, the n series with the highest
// (topk) or lowest (bottomk) values.
func applySecondStage(ctx context.Context, s secondStage, series []Series) []Series {
	type ref struct {
		series int
		v      float64
	}
	byTime := map[int64][]ref{}
	for i, ser := range series {
		if ctx.Err() != nil {
			return nil
		}
		for _, sample := range ser.Samples {
			byTime[sample.T.UnixNano()] = append(byTime[sample.T.UnixNano()], ref{i, sample.V})
		}
	}
	keep := map[int]map[int64]bool{}
	for t, refs := range byTime {
		if ctx.Err() != nil {
			return nil
		}
		slices.SortStableFunc(refs, func(a, b ref) int {
			if s.fn == "bottomk" {
				a, b = b, a
			}
			switch {
			case a.v > b.v:
				return -1
			case a.v < b.v:
				return 1
			}
			return 0
		})
		for _, r := range refs[:min(s.n, len(refs))] {
			if keep[r.series] == nil {
				keep[r.series] = map[int64]bool{}
			}
			keep[r.series][t] = true
		}
	}
	var out []Series
	for i, ser := range series {
		if ctx.Err() != nil {
			return nil
		}
		var samples []Sample
		for _, sample := range ser.Samples {
			if keep[i][sample.T.UnixNano()] {
				samples = append(samples, sample)
			}
		}
		if len(samples) > 0 {
			exemplars := slices.DeleteFunc(ser.Exemplars, func(e Exemplar) bool { return !keep[i][e.bucket] })
			out = append(out, Series{Labels: ser.Labels, Samples: samples, Exemplars: exemplars})
		}
	}
	return out
}

// PromLabels are a series' labels as Prometheus labels, which a dashboard
// widget is drawn from. Keep typed groups distinct even when their text is
// identical. Escape a leading # in a literal string.
func (s Series) PromLabels() labels.Labels {
	b := labels.NewScratchBuilder(len(s.Labels))
	for _, l := range s.Labels {
		if l.Key == "__name__" {
			continue
		}
		value := l.Value.Text()
		switch l.Value.K {
		case KindString:
			// Shared dashboards strip empty Prometheus labels, which would
			// merge compare() values from distinct attributes.
			if value == "" {
				value = "#empty"
			} else if strings.HasPrefix(value, "#") {
				value = "#" + value
			}
		case KindNil:
			value = "#nil"
		case KindArray:
			value = "#array:" + l.Value.key()
		case KindInt, KindFloat, KindBool:
			if l.Key != quantileLabel && l.Key != bucketLabel {
				value = "#" + l.Value.TypeName() + ":" + value
			}
		}
		b.Add(l.Key, value)
	}
	b.Sort()
	return b.Labels()
}

// PromValue is the result as a Prometheus matrix, or for an instant query a
// vector.
func (r *MetricsResult) PromValue() promparser.Value {
	if r.Instant {
		vector := promql.Vector{}
		for _, s := range r.Series {
			if len(s.Samples) > 0 {
				sample := s.Samples[len(s.Samples)-1]
				vector = append(vector, promql.Sample{Metric: s.PromLabels(), T: sample.T.UnixMilli(), F: sample.V})
			}
		}
		return vector
	}
	matrix := promql.Matrix{}
	for _, s := range r.Series {
		points := make([]promql.FPoint, len(s.Samples))
		for i, sample := range s.Samples {
			points[i] = promql.FPoint{T: sample.T.UnixMilli(), F: sample.V}
		}
		matrix = append(matrix, promql.Series{Metric: s.PromLabels(), Floats: points})
	}
	return matrix
}

// PromString formats a series' labels as Tempo's promLabels field does.
func (s Series) PromString() string {
	parts := make([]string, 0, len(s.Labels))
	for _, l := range s.Labels {
		parts = append(parts, l.Key+"="+strconv.Quote(l.Value.Text()))
	}
	return "{" + strings.Join(parts, ", ") + "}"
}

// thinExemplars keeps at most limit exemplars across the series, spread evenly
// over each series' time range.
func thinExemplars(series []Series, limit int) {
	total := 0
	for _, s := range series {
		total += len(s.Exemplars)
	}
	if total <= limit {
		return
	}
	for i := range series {
		ex := series[i].Exemplars
		if total == 0 {
			break
		}
		keep := len(ex) * limit / total
		total -= len(ex)
		limit -= keep
		if keep == 0 {
			series[i].Exemplars = nil
			continue
		}
		thinned := make([]Exemplar, 0, keep)
		for j := 0; j < keep; j++ {
			thinned = append(thinned, ex[j*len(ex)/keep])
		}
		series[i].Exemplars = thinned
	}
}
