package promquery

import (
	"context"
	"errors"
	"fmt"
	"slices"
	"sort"
	"strings"
	"sync"
	"time"

	"github.com/prometheus/common/model"

	"github.com/google/uuid"
	"github.com/prometheus/prometheus/model/histogram"
	"github.com/prometheus/prometheus/model/labels"
	"github.com/prometheus/prometheus/storage"
	"github.com/prometheus/prometheus/tsdb/chunkenc"
	"github.com/prometheus/prometheus/tsdb/chunks"
	"github.com/prometheus/prometheus/util/annotations"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
)

// Store is the telemetry a query reads: point metrics (gauges and counters) and
// distribution metrics (histograms).
type Store interface {
	MetricNames(ctx context.Context, projectId uuid.UUID, from, to time.Time) ([]string, error)
	SelectSeries(ctx context.Context, projectId uuid.UUID, sel shared.SeriesSelect) ([]shared.SeriesSamples, error)
	SeriesResolution(oldest time.Time, wantStep int) int
	HistogramMetrics(ctx context.Context, projectId uuid.UUID, from, to time.Time) ([]models.DiscoveredMetric, error)
	// HistogramGroups keeps each group's exact tag values and applies the selector
	// before the busiest groups are chosen.
	HistogramGroups(ctx context.Context, projectId uuid.UUID, sel shared.HistogramGroupSelect) ([]shared.HistogramGroup, bool, error)
}

type telemetryStore struct{}

func (telemetryStore) MetricNames(ctx context.Context, projectId uuid.UUID, from, to time.Time) ([]string, error) {
	return telemetry.MetricPointRepository.MetricNames(ctx, projectId, from, to)
}

func (telemetryStore) SelectSeries(ctx context.Context, projectId uuid.UUID, sel shared.SeriesSelect) ([]shared.SeriesSamples, error) {
	return telemetry.MetricPointRepository.SelectSeries(ctx, projectId, sel)
}

func (telemetryStore) SeriesResolution(oldest time.Time, wantStep int) int {
	return telemetry.MetricPointRepository.SeriesResolution(oldest, wantStep)
}

func (telemetryStore) HistogramMetrics(ctx context.Context, projectId uuid.UUID, from, to time.Time) ([]models.DiscoveredMetric, error) {
	return telemetry.MetricHistogramRepository.Discover(ctx, projectId, from, to)
}

func (telemetryStore) HistogramGroups(ctx context.Context, projectId uuid.UUID, sel shared.HistogramGroupSelect) ([]shared.HistogramGroup, bool, error) {
	return telemetry.MetricHistogramRepository.QueryGroups(ctx, projectId, sel)
}

// Variables so that tests can reach them.
var (
	// maxMetadataSeries bounds the series a label or series lookup collects; past
	// it the answer is cut short with a warning, as Prometheus' limit parameter does.
	maxMetadataSeries = 100_000
	// maxSamplesRead bounds the samples a query reads from storage, over all of
	// its selectors.
	maxSamplesRead = 5_000_000
)

// DefaultStore reads the configured telemetry backend.
var DefaultStore Store = telemetryStore{}

const (
	// maxMetricsPerSelector bounds how many metrics one selector may read, so that
	// {job="x"} on a project with thousands of metrics is refused instead of read.
	maxMetricsPerSelector = 200
	maxSeriesPerSelector  = 10_000
)

// LimitError is a query that asks for more than a query may read.
type LimitError struct{ msg string }

func (e *LimitError) Error() string { return e.msg }

type queryable struct {
	store     Store
	projectId uuid.UUID
	// step is the resolution of the samples read (a shared.SeriesStep*).
	step                    int
	counters                map[string]bool
	requireDistinctCounters bool
	refs                    names
}

func (q *queryable) Querier(mint, maxt int64) (storage.Querier, error) {
	return &querier{queryable: q, mint: mint, maxt: maxt, budget: maxSamplesRead}, nil
}

type querier struct {
	*queryable
	mint, maxt int64

	mu         sync.Mutex
	budget     int
	points     []string
	pointsFrom time.Time
	pointsRead bool
	histograms []models.DiscoveredMetric
	histsRead  bool
}

func (q *querier) Close() error { return nil }

func (q *querier) Select(ctx context.Context, sortSeries bool, hints *storage.SelectHints, matchers ...*labels.Matcher) storage.SeriesSet {
	from, to := q.mint, q.maxt
	if hints != nil {
		from, to = hints.Start, hints.End
	}
	pick := shared.SeriesPickAvg
	if hints != nil {
		switch hints.Func {
		case "max_over_time":
			pick = shared.SeriesPickMax
		case "min_over_time":
			pick = shared.SeriesPickMin
		}
	}
	set, err := q.selectSeries(ctx, time.UnixMilli(from).UTC(), time.UnixMilli(to).UTC(), q.step, pick, matchers, selectOptions{maxMetrics: maxMetricsPerSelector})
	if err != nil {
		return storage.ErrSeriesSet(err)
	}
	if sortSeries {
		sort.Slice(set.series, func(i, j int) bool { return labels.Compare(set.series[i].lset, set.series[j].lset) < 0 })
	}
	return set
}

// LabelValues and LabelNames read which series exist, without their samples.
func (q *querier) LabelValues(ctx context.Context, name string, hints *storage.LabelHints, matchers ...*labels.Matcher) ([]string, annotations.Annotations, error) {
	set, err := q.labelSeries(ctx, matchers)
	if err != nil {
		return nil, nil, err
	}
	seen := map[string]bool{}
	for _, s := range set.series {
		if v := s.lset.Get(name); v != "" {
			seen[v] = true
		}
	}
	return limitSorted(seen, hints), set.warnings, nil
}

func (q *querier) LabelNames(ctx context.Context, hints *storage.LabelHints, matchers ...*labels.Matcher) ([]string, annotations.Annotations, error) {
	set, err := q.labelSeries(ctx, matchers)
	if err != nil {
		return nil, nil, err
	}
	seen := map[string]bool{}
	for _, s := range set.series {
		s.lset.Range(func(l labels.Label) { seen[l.Name] = true })
	}
	return limitSorted(seen, hints), set.warnings, nil
}

func (q *querier) labelSeries(ctx context.Context, matchers []*labels.Matcher) (*seriesSet, error) {
	if len(matchers) == 0 {
		matchers = []*labels.Matcher{labels.MustNewMatcher(labels.MatchRegexp, model.MetricNameLabel, ".+")}
	}
	return q.selectSeries(ctx, time.UnixMilli(q.mint).UTC(), time.UnixMilli(q.maxt).UTC(), shared.SeriesStepDay, shared.SeriesPickAvg, matchers, selectOptions{seriesOnly: true})
}

type selectOptions struct {
	// maxMetrics, when set, refuses a selector that matches more metrics.
	maxMetrics int
	// seriesOnly reads which series exist and no samples, for the metadata
	// endpoints.
	seriesOnly bool
}

func limitSorted(seen map[string]bool, hints *storage.LabelHints) []string {
	out := make([]string, 0, len(seen))
	for v := range seen {
		out = append(out, v)
	}
	sort.Strings(out)
	if hints != nil && hints.Limit > 0 && len(out) > hints.Limit {
		out = out[:hints.Limit]
	}
	return out
}

// pointNames lists the point metrics with a sample from from on.
func (q *querier) pointNames(ctx context.Context, from time.Time) ([]string, error) {
	q.mu.Lock()
	defer q.mu.Unlock()
	if !q.pointsRead || !q.pointsFrom.Equal(from) {
		names, err := q.store.MetricNames(ctx, q.projectId, from, time.UnixMilli(q.maxt).UTC())
		if err != nil {
			return nil, &StorageError{err}
		}
		q.points, q.pointsFrom, q.pointsRead = names, from, true
	}
	return q.points, nil
}

func (q *querier) histogramMetrics(ctx context.Context) ([]models.DiscoveredMetric, error) {
	q.mu.Lock()
	defer q.mu.Unlock()
	if !q.histsRead {
		metrics, err := q.store.HistogramMetrics(ctx, q.projectId, time.UnixMilli(q.mint).UTC(), time.UnixMilli(q.maxt).UTC())
		if err != nil {
			return nil, &StorageError{err}
		}
		q.histograms, q.histsRead = metrics, true
	}
	return q.histograms, nil
}

// remaining is what is left of the query's read budget.
func (q *querier) remaining() int {
	q.mu.Lock()
	defer q.mu.Unlock()
	return q.budget
}

func (q *querier) spend(n int) {
	q.mu.Lock()
	defer q.mu.Unlock()
	q.budget -= n
}

func (q *querier) selectSeries(ctx context.Context, from, to time.Time, step int, pick shared.SeriesPick, matchers []*labels.Matcher, opts selectOptions) (*seriesSet, error) {
	var nameMatchers, labelMatchers []*labels.Matcher
	for _, m := range matchers {
		if m.Name == model.MetricNameLabel {
			nameMatchers = append(nameMatchers, m)
		} else {
			labelMatchers = append(labelMatchers, m)
		}
	}

	// A sample read reaches a step before the range (see selectPoints), so a metric
	// whose only samples are there is looked for there too.
	pointsFrom := time.UnixMilli(q.mint).UTC()
	if !opts.seriesOnly {
		pointsFrom = pointsFrom.Add(-time.Duration(step) * time.Second)
	}
	allPoints, err := q.pointNames(ctx, pointsFrom)
	if err != nil {
		return nil, err
	}
	allHistograms, err := q.histogramMetrics(ctx)
	if err != nil {
		return nil, err
	}
	// A name stored exactly as written is the only one it selects, so a.b is not
	// read along with a stored a_b; Prometheus falls back to escaped names the same
	// way, only when nothing has the name itself.
	stored := make(map[string]bool, len(allPoints)+len(allHistograms))
	for _, name := range allPoints {
		stored[name] = true
	}
	for _, h := range allHistograms {
		stored[h.Name] = true
	}
	exact := ""
	for _, m := range nameMatchers {
		if m.Type == labels.MatchEqual && stored[m.Value] {
			exact = m.Value
		}
	}
	acceptsName := func(name string) bool {
		if exact != "" && name != exact {
			return false
		}
		for _, m := range nameMatchers {
			if !matchesName(m, name) {
				return false
			}
		}
		return true
	}
	isHistogram := make(map[string]bool, len(allHistograms))
	var histograms []models.DiscoveredMetric
	for _, h := range allHistograms {
		isHistogram[h.Name] = true
		if acceptsName(h.Name) {
			histograms = append(histograms, h)
		}
	}
	// A name stored both ways (points of a release before histograms) is read as
	// the distribution, as the metric query does.
	var points []string
	for _, name := range allPoints {
		if !isHistogram[name] && acceptsName(name) {
			points = append(points, name)
		}
	}
	if opts.maxMetrics > 0 && len(points)+len(histograms) > opts.maxMetrics {
		return nil, &LimitError{fmt.Sprintf("the selector %s matches %d metrics; select at most %d by naming the metric", selectorString(matchers), len(points)+len(histograms), opts.maxMetrics)}
	}

	set := &seriesSet{i: -1}
	if len(points) > 0 {
		if err := q.selectPoints(ctx, set, points, from, to, step, pick, labelMatchers, opts.seriesOnly); err != nil {
			return nil, err
		}
	}
	for _, h := range histograms {
		if err := q.selectHistogram(ctx, set, h, from, to, step, labelMatchers, opts.seriesOnly); err != nil {
			return nil, err
		}
	}
	if opts.seriesOnly {
		if len(set.series) > maxMetadataSeries {
			sort.Slice(set.series, func(i, j int) bool { return labels.Compare(set.series[i].lset, set.series[j].lset) < 0 })
			set.series = set.series[:maxMetadataSeries]
			set.warnings.Add(fmt.Errorf("%w: more than %d series match; the answer covers the first %d", annotations.PromQLWarning, maxMetadataSeries, maxMetadataSeries))
		} else if set.lookupCut {
			set.warnings.Add(fmt.Errorf("%w: the lookup stopped after %d series, before every label matcher was applied; matching series past them may be missing", annotations.PromQLWarning, maxMetadataSeries))
		}
		return set, nil
	}
	if set.series, err = mergeDuplicateSeries(ctx, set.series, pick, q.requireDistinctCounters); err != nil {
		return nil, err
	}
	if len(set.series) > maxSeriesPerSelector {
		return nil, &LimitError{fmt.Sprintf("the selector %s matches more than %d series; add label matchers", selectorString(matchers), maxSeriesPerSelector)}
	}
	if err := q.buildHistograms(ctx, set.series); err != nil {
		return nil, err
	}
	return set, nil
}

func (q *querier) selectPoints(ctx context.Context, set *seriesSet, names []string, from, to time.Time, step int, pick shared.SeriesPick, matchers []*labels.Matcher, seriesOnly bool) error {
	// A rollup bucket stands for the state at its end (a counter's largest value is
	// its last), so its sample is stamped there: at any evaluation time only whole
	// buckets are visible, and rate() over them is not skewed by a partial one.
	shift := int64(step) * 1000
	sel := shared.SeriesSelect{Names: names, From: from.Add(-time.Duration(step) * time.Second), To: to, StepSeconds: step, Counters: q.counters, Pick: pick, MaxSamples: q.remaining()}
	if seriesOnly {
		sel = shared.SeriesSelect{Names: names, From: from, To: to, StepSeconds: shared.SeriesStepDay, SeriesOnly: true, MaxSamples: maxMetadataSeries + 1}
		shift = 0
	}
	for _, m := range matchers {
		if m.Type == labels.MatchEqual && m.Value != "" {
			sel.Filters = append(sel.Filters, shared.SeriesFilter{Key: m.Name, Value: m.Value})
		}
	}
	if sel.MaxSamples <= 0 {
		return tooManySamples()
	}
	rows, err := q.store.SelectSeries(ctx, q.projectId, sel)
	if errors.Is(err, shared.ErrTooManySamples) {
		return tooManySamples()
	}
	if err != nil {
		return &StorageError{err}
	}
	// Only equality matchers reach the store, so the series it stopped at may not
	// hold every one that matches the others.
	set.lookupCut = set.lookupCut || (seriesOnly && len(rows) > maxMetadataSeries)
	// Every sample read is charged, those of series the matchers drop too.
	read := 0
	for _, row := range rows {
		read += len(row.Samples)
		lset := q.seriesLabels(row.Name, row.Tags)
		if !matchAll(matchers, lset) {
			continue
		}
		if seriesOnly {
			set.series = append(set.series, &series{lset: lset})
			continue
		}
		if shift > 0 {
			for i := range row.Samples {
				row.Samples[i].T += shift
			}
		}
		set.series = append(set.series, &series{lset: lset, floats: row.Samples, counter: q.counters[row.Name]})
	}
	q.spend(read)
	return nil
}

// selectHistogram reads a distribution as a Prometheus native histogram: the
// stored scale is schema 3 of the native format bucket for bucket, and the stored
// per-minute histograms are added up from the start of the read, so the series is
// a counter that rate(), increase() and histogram_quantile() read as usual. Like
// any counter its absolute value means nothing; only its increase does. The
// series holds the stored histograms until buildHistograms adds them up, after
// series showing one label set are joined.
func (q *querier) selectHistogram(ctx context.Context, set *seriesSet, metric models.DiscoveredMetric, from, to time.Time, step int, matchers []*labels.Matcher, seriesOnly bool) error {
	keys := append([]string(nil), metric.TagKeys...)
	sort.Strings(keys)
	// A matcher is pushed down only when one tag of the metric can carry its label.
	// With both host.name and host_name, a series may show either under host_name
	// (see seriesLabels), so that matcher is left to matchAll.
	var pushed []shared.TagMatcher
	for _, m := range matchers {
		var named []string
		for _, key := range keys {
			if key == m.Name || escapeName(key, false) == m.Name {
				named = append(named, key)
			}
		}
		switch len(named) {
		case 0:
			if !m.Matches("") {
				return nil
			}
		case 1:
			pushed = append(pushed, shared.TagMatcher{Key: named[0], Type: tagMatchTypes[m.Type], Value: m.Value})
		}
	}
	intervalMinutes := max(step/60, 1)
	maxGroups := maxSeriesPerSelector
	perGroup := 0
	if seriesOnly {
		// One interval over the whole range: only the groups are needed.
		intervalMinutes = max(int(to.Sub(from).Minutes())+1, 1)
		maxGroups = maxMetadataSeries
	} else {
		// A histogram read keeps at most MaxTimeSeriesBuckets intervals per group
		// (ClickHouse cuts the rows off past that, without saying so), so a long
		// range at a short step is read at a wider interval.
		perGroup = max(int(to.Sub(from)/(time.Duration(intervalMinutes)*time.Minute))+2, 1)
		for perGroup > shared.MaxTimeSeriesBuckets {
			intervalMinutes = max(intervalMinutes*perGroup/shared.MaxTimeSeriesBuckets, intervalMinutes+1)
			perGroup = max(int(to.Sub(from)/(time.Duration(intervalMinutes)*time.Minute))+2, 1)
		}
		// Every group holds a histogram per interval, so the groups read are bounded
		// by what is left of the sample budget before anything is loaded.
		maxGroups = min(maxGroups, q.remaining()/perGroup)
		if maxGroups <= 0 {
			return tooManySamples()
		}
	}
	interval := time.Duration(intervalMinutes) * time.Minute
	if !seriesOnly {
		from = from.Add(-interval)
	}
	groups, truncated, err := q.store.HistogramGroups(ctx, q.projectId, shared.HistogramGroupSelect{
		Name: metric.Name, From: from, To: to, IntervalMinutes: intervalMinutes, GroupBy: keys, MaxGroups: maxGroups,
		Matchers: pushed,
		Keep:     func(tags map[string]string) bool { return matchAll(matchers, q.seriesLabels(metric.Name, tags)) },
	})
	if err != nil {
		return &StorageError{err}
	}
	if truncated {
		set.warnings.Add(fmt.Errorf("%w: %s has more than %d series; only the busiest are read", annotations.PromQLWarning, metric.Name, maxGroups))
	}

	// Each stored histogram is charged one sample here, so that the next selector's
	// read is bounded by it; buildHistograms charges the rest of its size.
	read, budget := 0, q.remaining()
	for _, g := range groups {
		lset := q.seriesLabels(metric.Name, g.Tags)
		if !matchAll(matchers, lset) {
			continue
		}
		if seriesOnly {
			set.series = append(set.series, &series{lset: lset})
			continue
		}
		points := shared.SpreadHistogramPoints(g.Points, intervalMinutes, from, to)
		read += len(points)
		if read > budget {
			return tooManySamples()
		}
		s := &series{lset: lset, histogram: true, stored: make([]storedHist, len(points))}
		for i, p := range points {
			// Stamped at the end of its interval, like a rollup bucket of points.
			s.stored[i] = storedHist{t: p.Timestamp.Add(interval).UnixMilli(), h: p.Hist}
		}
		set.series = append(set.series, s)
	}
	q.spend(read)
	return nil
}

var tagMatchTypes = map[labels.MatchType]shared.TagMatchType{
	labels.MatchEqual:     shared.TagEqual,
	labels.MatchNotEqual:  shared.TagNotEqual,
	labels.MatchRegexp:    shared.TagRegexp,
	labels.MatchNotRegexp: shared.TagNotRegexp,
}

// buildHistograms turns the stored histograms of every histogram series into the
// running total the series shows. A histogram is charged by its size, as the
// engine counts it against MaxSamples, and the budget is checked while they are
// built: each point is a copy of the running total with every bucket seen so far,
// so building them all first could take gigabytes.
func (q *querier) buildHistograms(ctx context.Context, all []*series) error {
	read, budget := 0, q.remaining()
	for _, s := range all {
		if !s.histogram {
			continue
		}
		if err := ctx.Err(); err != nil {
			return err
		}
		sort.SliceStable(s.stored, func(i, j int) bool { return s.stored[i].t < s.stored[j].t })
		running := shared.NewHistogram()
		s.hists = make([]histPoint, 0, len(s.stored))
		for i, p := range s.stored {
			running.Merge(p.h)
			if i+1 < len(s.stored) && s.stored[i+1].t == p.t {
				continue
			}
			h := nativeHistogram(running)
			// One sample of each was charged when it was read.
			read += max(h.Size()/16, 1) - 1
			if read > budget {
				return tooManySamples()
			}
			s.hists = append(s.hists, histPoint{t: p.t, h: h})
		}
		s.stored = nil
	}
	q.spend(read)
	return nil
}

// mergeDuplicateSeries joins stored series that show the same label set, which
// the engine refuses ("vector cannot contain metrics with the same labelset"):
// two tag sets that differ only by an empty value ({a:""} and {}, as Prometheus
// has no empty labels), or by two tags whose names escape to one label. Prometheus
// would have stored them as one series, so they are read as one. Counters and
// histograms are running totals, so their increases are added up; gauges are
// interleaved, and two samples at one time are combined the way the read picked
// its rollup value. Each takes time in the number of samples, not in samples
// times series, so that a thousand series joined into one stay cheap.
func mergeDuplicateSeries(ctx context.Context, all []*series, pick shared.SeriesPick, requireDistinctCounters bool) ([]*series, error) {
	byKey := make(map[string][]*series, len(all))
	order := make([]string, 0, len(all))
	for _, s := range all {
		key := s.lset.String()
		if s.histogram {
			key += "\x00h"
		}
		if _, ok := byKey[key]; !ok {
			order = append(order, key)
		}
		byKey[key] = append(byKey[key], s)
	}
	if len(order) == len(all) {
		return all, nil
	}
	out := make([]*series, 0, len(order))
	for _, key := range order {
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		group := byKey[key]
		switch {
		case len(group) == 1:
			out = append(out, group[0])
		case group[0].histogram:
			// Stored histograms are increments, so the series' are only concatenated
			// and buildHistograms adds them up.
			var stored []storedHist
			for _, s := range group {
				stored = append(stored, s.stored...)
			}
			out = append(out, &series{lset: group[0].lset, histogram: true, stored: stored})
		case group[0].counter:
			if requireDistinctCounters {
				return nil, errors.New("multiple counters map to the same PromQL labels; use distinct, nonempty labels for each counter")
			}
			out = append(out, &series{lset: group[0].lset, floats: sumCounters(group), counter: true})
		default:
			out = append(out, &series{lset: group[0].lset, floats: interleaveGauges(group, pick)})
		}
	}
	return out, nil
}

// sumCounters adds up counters by their increases. A counter that resets (a
// restarted process) starts again from zero, so its increase across the reset is
// its new value; adding up the raw values instead would let another counter's
// growth hide the drop, and rate() would miss the reset.
func sumCounters(group []*series) []shared.SeriesSample {
	n := 0
	for _, s := range group {
		n += len(s.floats)
	}
	increases := make([]shared.SeriesSample, 0, n)
	for _, s := range group {
		prev := 0.0
		for i, p := range s.floats {
			increase := p.V - prev
			if i > 0 && p.V < prev {
				increase = p.V
			}
			increases = append(increases, shared.SeriesSample{T: p.T, V: increase})
			prev = p.V
		}
	}
	sort.SliceStable(increases, func(i, j int) bool { return increases[i].T < increases[j].T })
	out := make([]shared.SeriesSample, 0, len(increases))
	sum := 0.0
	for i, p := range increases {
		sum += p.V
		if i+1 < len(increases) && increases[i+1].T == p.T {
			continue
		}
		out = append(out, shared.SeriesSample{T: p.T, V: sum})
	}
	return out
}

func interleaveGauges(group []*series, pick shared.SeriesPick) []shared.SeriesSample {
	type acc struct {
		v float64
		n int
	}
	at := map[int64]*acc{}
	for _, s := range group {
		for _, p := range s.floats {
			a, ok := at[p.T]
			switch {
			case !ok:
				at[p.T] = &acc{v: p.V, n: 1}
			case pick == shared.SeriesPickMax:
				a.v = max(a.v, p.V)
			case pick == shared.SeriesPickMin:
				a.v = min(a.v, p.V)
			default:
				a.v += p.V
				a.n++
			}
		}
	}
	out := make([]shared.SeriesSample, 0, len(at))
	for t, a := range at {
		out = append(out, shared.SeriesSample{T: t, V: a.v / float64(a.n)})
	}
	sort.Slice(out, func(i, j int) bool { return out[i].T < out[j].T })
	return out
}

func (q *querier) seriesLabels(name string, tags map[string]string) labels.Labels {
	keys := make([]string, 0, len(tags))
	for key, value := range tags {
		if value != "" {
			keys = append(keys, key)
		}
	}
	sort.Strings(keys)
	b := labels.NewScratchBuilder(len(keys) + 1)
	b.Add(model.MetricNameLabel, q.refs.metricName(name))
	// A tag spelled exactly as the label goes first, so a stored host_name is the
	// host_name label even when host.name is stored too. A tag named __name__
	// cannot replace the metric name.
	seen := map[string]bool{model.MetricNameLabel: true}
	for _, key := range keys {
		if !seen[key] && slices.Contains(q.refs.labelNames(key), key) {
			seen[key] = true
			b.Add(key, tags[key])
		}
	}
	for _, key := range keys {
		for _, label := range q.refs.labelNames(key) {
			if !seen[label] {
				seen[label] = true
				b.Add(label, tags[key])
			}
		}
	}
	b.Sort()
	return b.Labels()
}

func matchAll(matchers []*labels.Matcher, lset labels.Labels) bool {
	for _, m := range matchers {
		if !m.Matches(lset.Get(m.Name)) {
			return false
		}
	}
	return true
}

func tooManySamples() error {
	return &LimitError{fmt.Sprintf("the query reads more than %d samples; shorten the range, raise the step or add label matchers", maxSamplesRead)}
}

func selectorString(matchers []*labels.Matcher) string {
	parts := make([]string, len(matchers))
	for i, m := range matchers {
		parts[i] = m.String()
	}
	return "{" + strings.Join(parts, ", ") + "}"
}

func nativeHistogram(h *shared.Histogram) *histogram.FloatHistogram {
	fh := &histogram.FloatHistogram{
		Schema:        shared.HistogramScale,
		ZeroThreshold: shared.HistogramZeroThreshold,
		ZeroCount:     h.Zero,
		Count:         h.Count,
		Sum:           h.Sum,
	}
	indexes := make([]int32, 0, len(h.Buckets))
	for i, count := range h.Buckets {
		if count != 0 {
			indexes = append(indexes, i)
		}
	}
	sort.Slice(indexes, func(a, b int) bool { return indexes[a] < indexes[b] })
	// Stored bucket i holds (2^(i/8), 2^((i+1)/8)], which is native bucket i+1.
	var prev int32
	for n, i := range indexes {
		native := i + 1
		switch {
		case n == 0:
			fh.PositiveSpans = append(fh.PositiveSpans, histogram.Span{Offset: native, Length: 1})
		case native == prev+1:
			fh.PositiveSpans[len(fh.PositiveSpans)-1].Length++
		default:
			fh.PositiveSpans = append(fh.PositiveSpans, histogram.Span{Offset: native - prev - 1, Length: 1})
		}
		fh.PositiveBuckets = append(fh.PositiveBuckets, h.Buckets[i])
		prev = native
	}
	return fh
}

type seriesSet struct {
	series   []*series
	i        int
	warnings annotations.Annotations
	// lookupCut is a series lookup that the store stopped short.
	lookupCut bool
}

func (s *seriesSet) Next() bool {
	s.i++
	return s.i < len(s.series)
}

func (s *seriesSet) At() storage.Series                { return s.series[s.i] }
func (s *seriesSet) Err() error                        { return nil }
func (s *seriesSet) Warnings() annotations.Annotations { return s.warnings }

type histPoint struct {
	t int64
	h *histogram.FloatHistogram
}

type series struct {
	lset   labels.Labels
	floats []shared.SeriesSample
	hists  []histPoint
	// counter marks floats that only grow, which are added up when merged.
	counter bool
	// histogram marks a distribution, whose stored histograms (one per interval,
	// not added up) are turned into hists by buildHistograms.
	histogram bool
	stored    []storedHist
}

type storedHist struct {
	t int64
	h *shared.Histogram
}

func (s *series) Labels() labels.Labels { return s.lset }

// Iterator walks the samples with Prometheus' list iterator; the histogram one
// copies each histogram out, since the engine may write into what it is handed.
func (s *series) Iterator(chunkenc.Iterator) chunkenc.Iterator {
	if s.hists != nil {
		return storage.NewListSeriesIteratorWithCopy(histSamples(s.hists))
	}
	return storage.NewListSeriesIterator(floatSamples(s.floats))
}

type floatSamples []shared.SeriesSample

func (s floatSamples) Get(i int) chunks.Sample { return floatSample{&s[i]} }
func (s floatSamples) Len() int                { return len(s) }

// floatSample is one pointer, so handing it out as an interface allocates nothing.
type floatSample struct{ s *shared.SeriesSample }

func (s floatSample) T() int64                      { return s.s.T }
func (s floatSample) ST() int64                     { return 0 }
func (s floatSample) F() float64                    { return s.s.V }
func (s floatSample) H() *histogram.Histogram       { return nil }
func (s floatSample) FH() *histogram.FloatHistogram { return nil }
func (s floatSample) Type() chunkenc.ValueType      { return chunkenc.ValFloat }
func (s floatSample) Copy() chunks.Sample           { c := *s.s; return floatSample{&c} }

type histSamples []histPoint

func (s histSamples) Get(i int) chunks.Sample { return (*histSample)(&s[i]) }
func (s histSamples) Len() int                { return len(s) }

type histSample histPoint

func (s *histSample) T() int64                      { return s.t }
func (s *histSample) ST() int64                     { return 0 }
func (s *histSample) F() float64                    { return 0 }
func (s *histSample) H() *histogram.Histogram       { return nil }
func (s *histSample) FH() *histogram.FloatHistogram { return s.h }
func (s *histSample) Type() chunkenc.ValueType      { return chunkenc.ValFloatHistogram }
func (s *histSample) Copy() chunks.Sample           { return &histSample{t: s.t, h: s.h.Copy()} }
