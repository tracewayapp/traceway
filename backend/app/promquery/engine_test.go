package promquery

import (
	"context"
	"errors"
	"fmt"
	"math"
	"sort"
	"strings"
	"testing"
	"time"

	"github.com/prometheus/common/model"

	"github.com/google/uuid"
	"github.com/prometheus/prometheus/model/labels"
	"github.com/prometheus/prometheus/promql"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
)

type memSeries struct {
	name    string
	tags    map[string]string
	samples []shared.SeriesSample
}

type memHistogram struct {
	name string
	tags map[string]string
	at   time.Time
	hist *shared.Histogram
}

// memStore is a Store over in-memory rows, with the storage's filter semantics.
type memStore struct {
	points     []memSeries
	histograms []memHistogram
	// resolution, when set, overrides the step a read is served at.
	resolution int
	selects    []shared.SeriesSelect
	// histogramReads records each histogram read's range and interval.
	histogramReads []histogramRead
}

type histogramRead struct {
	from, to        time.Time
	intervalMinutes int
}

func (m *memStore) MetricNames(_ context.Context, _ uuid.UUID, _, _ time.Time) ([]string, error) {
	seen := map[string]bool{}
	var out []string
	for _, s := range m.points {
		if !seen[s.name] {
			seen[s.name] = true
			out = append(out, s.name)
		}
	}
	sort.Strings(out)
	return out, nil
}

func likeKey(pattern, key string) bool {
	if len(pattern) != len(key) {
		return false
	}
	for i := range pattern {
		if pattern[i] != '_' && pattern[i] != key[i] {
			return false
		}
	}
	return true
}

func (m *memStore) SelectSeries(_ context.Context, _ uuid.UUID, sel shared.SeriesSelect) ([]shared.SeriesSamples, error) {
	m.selects = append(m.selects, sel)
	wanted := map[string]bool{}
	for _, n := range sel.Names {
		wanted[n] = true
	}
	var out []shared.SeriesSamples
	total := 0
	for _, s := range m.points {
		if !wanted[s.name] {
			continue
		}
		keep := true
		for _, f := range sel.Filters {
			found := false
			for k, v := range s.tags {
				if v == f.Value && (k == f.Key || (!f.KeyIsExact() && likeKey(f.Key, k))) {
					found = true
				}
			}
			keep = keep && found
		}
		if !keep {
			continue
		}
		var samples []shared.SeriesSample
		if sel.StepSeconds == 0 {
			for _, p := range s.samples {
				if p.T >= sel.From.UnixMilli() && p.T <= sel.To.UnixMilli() {
					samples = append(samples, p)
				}
			}
		} else {
			step := int64(sel.StepSeconds) * 1000
			type agg struct{ sum, min, max, n float64 }
			buckets := map[int64]*agg{}
			for _, p := range s.samples {
				if p.T < sel.From.UnixMilli() || p.T > sel.To.UnixMilli() {
					continue
				}
				b := p.T / step * step
				a, ok := buckets[b]
				if !ok {
					a = &agg{min: p.V, max: p.V}
					buckets[b] = a
				}
				a.sum += p.V
				a.n++
				a.min = math.Min(a.min, p.V)
				a.max = math.Max(a.max, p.V)
			}
			for b, a := range buckets {
				samples = append(samples, shared.SeriesSample{T: b, V: sel.SeriesValue(s.name, a.sum/a.n, a.min, a.max)})
			}
			sort.Slice(samples, func(i, j int) bool { return samples[i].T < samples[j].T })
		}
		if sel.SeriesOnly {
			if sel.MaxSamples > 0 && len(out) > sel.MaxSamples {
				break
			}
			if len(samples) > 0 {
				out = append(out, shared.SeriesSamples{Name: s.name, Tags: s.tags})
			}
			continue
		}
		total += len(samples)
		if sel.MaxSamples > 0 && total > sel.MaxSamples {
			return nil, shared.ErrTooManySamples
		}
		if len(samples) > 0 {
			out = append(out, shared.SeriesSamples{Name: s.name, Tags: s.tags, Samples: samples})
		}
	}
	return out, nil
}

func (m *memStore) SeriesResolution(_ time.Time, want int) int {
	if m.resolution > want {
		return m.resolution
	}
	return want
}

func (m *memStore) HistogramMetrics(_ context.Context, _ uuid.UUID, _, _ time.Time) ([]models.DiscoveredMetric, error) {
	keys := map[string]map[string]bool{}
	var order []string
	for _, h := range m.histograms {
		if keys[h.name] == nil {
			keys[h.name] = map[string]bool{}
			order = append(order, h.name)
		}
		for k := range h.tags {
			keys[h.name][k] = true
		}
	}
	var out []models.DiscoveredMetric
	for _, name := range order {
		d := models.DiscoveredMetric{Name: name}
		for k := range keys[name] {
			d.TagKeys = append(d.TagKeys, k)
		}
		out = append(out, d)
	}
	return out, nil
}

func (m *memStore) HistogramGroups(_ context.Context, _ uuid.UUID, sel shared.HistogramGroupSelect) ([]shared.HistogramGroup, bool, error) {
	m.histogramReads = append(m.histogramReads, histogramRead{sel.From, sel.To, sel.IntervalMinutes})
	matches, err := shared.CompileTagMatchers(sel.Matchers)
	if err != nil {
		return nil, false, err
	}
	interval := time.Duration(sel.IntervalMinutes) * time.Minute
	byIdentity := map[string][]shared.HistogramSeriesPoint{}
	for _, h := range m.histograms {
		if h.name != sel.Name || h.at.Before(sel.From) || h.at.After(sel.To) || !matches(h.tags) {
			continue
		}
		values := make([]string, len(sel.GroupBy))
		for i, k := range sel.GroupBy {
			values[i] = h.tags[k]
		}
		id := shared.HistogramGroupIdentity(values)
		byIdentity[id] = append(byIdentity[id], shared.HistogramSeriesPoint{Timestamp: h.at.Truncate(interval), Hist: h.hist, GrainSeconds: 60})
	}
	return shared.HistogramGroups(byIdentity, sel.GroupBy), false, nil
}

var t0 = time.Date(2026, 12, 1, 12, 0, 0, 0, time.UTC)

// counter reports a series that grows by perSecond every 10 seconds for an hour.
func counter(name string, tags map[string]string, perSecond float64) memSeries {
	s := memSeries{name: name, tags: tags}
	for i := 0; i <= 360; i++ {
		s.samples = append(s.samples, shared.SeriesSample{T: t0.Add(time.Duration(i) * 10 * time.Second).UnixMilli(), V: float64(i) * 10 * perSecond})
	}
	return s
}

func gauge(name string, tags map[string]string, value float64) memSeries {
	s := memSeries{name: name, tags: tags}
	for i := 0; i <= 360; i++ {
		s.samples = append(s.samples, shared.SeriesSample{T: t0.Add(time.Duration(i) * 10 * time.Second).UnixMilli(), V: value})
	}
	return s
}

func instant(t *testing.T, store Store, query string, at time.Time, filters map[string]string) promql.Vector {
	t.Helper()
	var out promql.Vector
	err := Run(context.Background(), Request{Query: query, Start: at, End: at, Store: store, TagFilters: filters, Counters: map[string]bool{"http.server.requests": true}}, func(res Result) error {
		v, ok := res.Value.(promql.Vector)
		if !ok {
			return fmt.Errorf("want a vector, got %s", res.Value.Type())
		}
		out = append(promql.Vector(nil), v...)
		for i := range out {
			out[i].Metric = out[i].Metric.Copy()
			if out[i].H != nil {
				out[i].H = out[i].H.Copy()
			}
		}
		return nil
	})
	if err != nil {
		t.Fatalf("%s: %v", query, err)
	}
	sort.Slice(out, func(i, j int) bool { return labels.Compare(out[i].Metric, out[j].Metric) < 0 })
	return out
}

func near(a, b float64) bool { return math.Abs(a-b) <= 1e-6*math.Max(1, math.Abs(b)) }

func TestRateOfAnEscapedCounterName(t *testing.T) {
	store := &memStore{points: []memSeries{
		counter("http.server.requests", map[string]string{"host.name": "a"}, 2),
		counter("http.server.requests", map[string]string{"host.name": "b"}, 3),
	}}
	at := t0.Add(30 * time.Minute)

	v := instant(t, store, `sum by (host_name) (rate(http_server_requests[5m]))`, at, nil)
	if len(v) != 2 || v[0].Metric.Get("host_name") != "a" || !near(v[0].F, 2) || !near(v[1].F, 3) {
		t.Fatalf("escaped names must group by the dotted tag: %v", v)
	}

	v = instant(t, store, `sum by ("host.name") (rate({"http.server.requests"}[5m]))`, at, nil)
	if len(v) != 2 || v[1].Metric.Get("host.name") != "b" || !near(v[1].F, 3) {
		t.Fatalf("UTF-8 names must keep the dot: %v", v)
	}

	v = instant(t, store, `http_server_requests{host_name="b"}`, at, nil)
	if len(v) != 1 || v[0].Metric.Get(model.MetricNameLabel) != "http_server_requests" || v[0].Metric.Get("host_name") != "b" {
		t.Fatalf("an escaped selector shows the escaped names: %v", v)
	}
	if f := store.selects[len(store.selects)-1].Filters; len(f) != 1 || f[0].Key != "host_name" || f[0].Value != "b" {
		t.Fatalf("an equality matcher must reach the storage: %+v", f)
	}
}

func TestNegativeNameMatcherExcludesBothSpellings(t *testing.T) {
	store := &memStore{points: []memSeries{
		gauge("system.cpu.utilization", nil, 1),
		gauge("system.memory.utilization", nil, 2),
	}}
	v := instant(t, store, `{__name__=~"system.*", __name__!="system_cpu_utilization"}`, t0.Add(time.Minute), nil)
	if len(v) != 1 || v[0].Metric.Get(model.MetricNameLabel) != "system.memory.utilization" {
		t.Fatalf("got %v", v)
	}
}

func TestTagFiltersAreAddedToEverySelector(t *testing.T) {
	store := &memStore{points: []memSeries{
		gauge("queue.depth", map[string]string{"server_name": "a", "account": "one"}, 5),
		gauge("queue.depth", map[string]string{"server_name": "b", "account": "two"}, 7),
	}}
	at := t0.Add(time.Minute)
	v := instant(t, store, `sum(queue_depth)`, at, map[string]string{"account": "one"})
	if len(v) != 1 || !near(v[0].F, 5) {
		t.Fatalf("got %v", v)
	}
	// A saved matcher can only narrow what the filter allows.
	v = instant(t, store, `sum(queue_depth{account="two"})`, at, map[string]string{"account": "one"})
	if len(v) != 0 {
		t.Fatalf("the filter must win over the query: %v", v)
	}
}

func TestBothSpellingsOfATagInOneQuery(t *testing.T) {
	store := &memStore{points: []memSeries{
		counter("http.server.requests", map[string]string{"host.name": "a"}, 2),
		counter("http.server.requests", map[string]string{"host.name": "b"}, 3),
	}}
	at := t0.Add(30 * time.Minute)

	v := instant(t, store, `sum by (host_name) (rate(http_server_requests[5m]))`, at, map[string]string{"host.name": "b"})
	if len(v) != 1 || v[0].Metric.Get("host_name") != "b" || !near(v[0].F, 3) {
		t.Fatalf("a dashboard filter on the dotted tag must narrow a query that groups by the escaped one: %v", v)
	}

	v = instant(t, store, `sum by (host_name) (rate(http_server_requests{host_name=~"a|b", "host.name"="a"}[5m]))`, at, nil)
	if len(v) != 1 || v[0].Metric.Get("host_name") != "a" || !near(v[0].F, 2) {
		t.Fatalf("matchers on both spellings must both apply: %v", v)
	}
}

func TestHistogramQuantileOfADistribution(t *testing.T) {
	store := &memStore{}
	for minute := 0; minute < 30; minute++ {
		h := shared.NewHistogram()
		for i := 1; i <= 100; i++ {
			h.Observe(float64(i*10), 1)
		}
		store.histograms = append(store.histograms, memHistogram{name: "browser.web_vital.lcp", tags: map[string]string{"browser.name": "Chrome"}, at: t0.Add(time.Duration(minute) * time.Minute), hist: h})
	}
	at := t0.Add(20 * time.Minute)

	v := instant(t, store, `histogram_quantile(0.5, sum(rate(browser_web_vital_lcp[10m])))`, at, nil)
	if len(v) != 1 || math.Abs(v[0].F-500)/500 > 0.1 {
		t.Fatalf("p50 of 10..1000 should be about 500: %v", v)
	}
	v = instant(t, store, `sum(increase(browser_web_vital_lcp{browser_name="Chrome"}[10m]))`, at, nil)
	if len(v) != 1 || v[0].H == nil || math.Abs(v[0].H.Count-1000)/1000 > 0.15 {
		t.Fatalf("ten minutes hold about 1000 observations: %v", v)
	}
}

func TestAHistogramIsChargedByItsSize(t *testing.T) {
	defer func(limit int) { maxSamplesRead = limit }(maxSamplesRead)
	maxSamplesRead = 200
	store := &memStore{}
	for minute := 0; minute < 30; minute++ {
		h := shared.NewHistogram()
		for i := 1; i <= 100; i++ {
			h.Observe(float64(i*10), 1)
		}
		store.histograms = append(store.histograms, memHistogram{name: "browser.web_vital.lcp", at: t0.Add(time.Duration(minute) * time.Minute), hist: h})
	}
	// Thirty histograms of about fifty buckets each are far more than 200 samples.
	err := Run(context.Background(), Request{Query: `browser_web_vital_lcp[30m]`, Start: t0.Add(30 * time.Minute), End: t0.Add(30 * time.Minute), Store: store}, func(Result) error { return nil })
	var limit *LimitError
	if !errors.As(err, &limit) {
		t.Fatalf("want a LimitError, got %v", err)
	}
}

func TestALongHistogramReadKeepsToTheIntervalsAGroupMayHold(t *testing.T) {
	store := &memStore{}
	h := shared.NewHistogram()
	h.Observe(10, 1)
	store.histograms = append(store.histograms, memHistogram{name: "browser.web_vital.lcp", at: t0, hist: h})
	end := t0.Add(72 * time.Hour)
	err := Run(context.Background(), Request{Query: `sum(rate(browser_web_vital_lcp[5m]))`, Start: t0, End: end, Step: time.Minute, Store: store}, func(Result) error { return nil })
	if err != nil {
		t.Fatal(err)
	}
	if len(store.histogramReads) == 0 {
		t.Fatal("no histogram read")
	}
	for _, r := range store.histogramReads {
		if intervals := int(r.to.Sub(r.from)/(time.Duration(r.intervalMinutes)*time.Minute)) + 1; intervals > shared.MaxTimeSeriesBuckets {
			t.Fatalf("a read of %s at %d minutes holds %d intervals per group", r.to.Sub(r.from), r.intervalMinutes, intervals)
		}
	}
}

func TestAHistogramMatcherFindsEitherSpellingOfATag(t *testing.T) {
	store := &memStore{}
	for minute := 0; minute < 10; minute++ {
		for _, tags := range []map[string]string{{"host.name": "a", "host_name": "", "region": "x"}, {"host.name": "", "host_name": "a", "region": "y"}} {
			h := shared.NewHistogram()
			h.Observe(10, 1)
			store.histograms = append(store.histograms, memHistogram{name: "lat", tags: tags, at: t0.Add(time.Duration(minute) * time.Minute), hist: h})
		}
	}
	v := instant(t, store, `sum(increase(lat{host_name="a"}[10m]))`, t0.Add(10*time.Minute), nil)
	if len(v) != 1 || v[0].H == nil || v[0].H.Count < 15 {
		t.Fatalf("both series show host_name=a and must both be read: %v", v)
	}
}

func TestANegatedSubqueryReadsTheOppositeExtreme(t *testing.T) {
	s := memSeries{name: "queue.depth"}
	for i := 0; i <= 360; i++ {
		s.samples = append(s.samples, shared.SeriesSample{T: t0.Add(time.Duration(i) * 10 * time.Second).UnixMilli(), V: float64(1 + 4*(i%2))})
	}
	store := &memStore{points: []memSeries{s}, resolution: shared.SeriesStepMinute}
	at := t0.Add(40 * time.Minute)
	if v := instant(t, store, `max_over_time((-queue_depth)[30m:1m])`, at, nil); len(v) != 1 || v[0].F != -1 {
		t.Fatalf("the largest of -x is minus the smallest x, -1: %v", v)
	}
	if v := instant(t, store, `min_over_time((-(-queue_depth))[30m:1m])`, at, nil); len(v) != 1 || v[0].F != 1 {
		t.Fatalf("two negations cancel: %v", v)
	}
	if v := instant(t, store, `max_over_time(queue_depth[30m:1m])`, at, nil); len(v) != 1 || v[0].F != 5 {
		t.Fatalf("got %v", v)
	}
}

func TestSeriesThatShowTheSameLabelsAreReadAsOne(t *testing.T) {
	store := &memStore{points: []memSeries{
		gauge("queue.depth", map[string]string{"zone": ""}, 1),
		gauge("queue.depth", nil, 3),
		gauge("queue.depth", map[string]string{"__name__": "other", "zone": "eu"}, 7),
		counter("http.server.requests", map[string]string{"zone": ""}, 2),
		counter("http.server.requests", nil, 3),
	}}
	at := t0.Add(30 * time.Minute)
	v := instant(t, store, `queue_depth`, at, nil)
	if len(v) != 2 {
		t.Fatalf("want the merged series and the eu one: %v", v)
	}
	for _, s := range v {
		if s.Metric.Get(model.MetricNameLabel) != "queue_depth" {
			t.Fatalf("a tag named __name__ must not rename the metric: %v", s.Metric)
		}
		if s.Metric.Get("zone") == "" && s.F != 2 {
			t.Fatalf("two gauges at one time are averaged: %v", s)
		}
	}
	if v := instant(t, store, `rate(http_server_requests[5m])`, at, nil); len(v) != 1 || !near(v[0].F, 5) {
		t.Fatalf("two counters with one label set add up: %v", v)
	}
}

func TestHistogramsThatShowTheSameLabelsAddUp(t *testing.T) {
	store := &memStore{}
	for minute := 0; minute < 10; minute++ {
		for _, tags := range []map[string]string{{"host.name": "a", "host_name": ""}, {"host.name": "", "host_name": "a"}} {
			h := shared.NewHistogram()
			h.Observe(10, 1)
			store.histograms = append(store.histograms, memHistogram{name: "lat", tags: tags, at: t0.Add(time.Duration(minute) * time.Minute), hist: h})
		}
	}
	v := instant(t, store, `increase(lat{host_name="a"}[10m])`, t0.Add(10*time.Minute), nil)
	if len(v) != 1 || v[0].H == nil || v[0].H.Count < 15 {
		t.Fatalf("both stored series are one series and add up: %v", v)
	}
}

func TestNativeHistogramBucketsMatchTheStoredScale(t *testing.T) {
	h := shared.NewHistogram()
	h.Observe(3, 1)
	h.Observe(3.1, 1)
	h.Observe(100, 2)
	h.Observe(0, 1)
	fh := nativeHistogram(h)
	if err := fh.Validate(); err != nil {
		t.Fatal(err)
	}
	if fh.Count != 5 || fh.ZeroCount != 1 {
		t.Fatalf("%v", fh)
	}
	for it := fh.PositiveBucketIterator(); it.Next(); {
		b := it.At()
		if b.Count == 2 && !(b.Lower < 100 && 100 <= b.Upper) {
			t.Fatalf("100 landed in %v", b)
		}
		if b.Count == 2 && b.Lower < 4 && !(b.Lower < 3 && 3.1 <= b.Upper) {
			t.Fatalf("3 and 3.1 landed in %v", b)
		}
	}
}

func TestQueryErrorsAreTyped(t *testing.T) {
	store := &memStore{}
	for i := 0; i < maxMetricsPerSelector+1; i++ {
		store.points = append(store.points, gauge(fmt.Sprintf("m%d", i), map[string]string{"job": "x"}, 1))
	}
	for query, want := range map[string]ErrorType{
		`sum(`:                   ErrorBadData,
		`{job="x"}`:              ErrorExecution,
		`m1 + on(job) {job="x"}`: ErrorExecution,
	} {
		err := Run(context.Background(), Request{Query: query, Start: t0, End: t0, Store: store}, func(Result) error { return nil })
		var perr *Error
		if !errors.As(err, &perr) || perr.Type != want {
			t.Fatalf("%s: want %s, got %v", query, want, err)
		}
	}
}

func TestReadPlanPicksTheCoarsestStepThatKeepsRangesFull(t *testing.T) {
	for _, tc := range []struct {
		query string
		step  time.Duration
		want  int
	}{
		{`up`, 0, shared.SeriesStepRaw},
		{`up`, 15 * time.Second, shared.SeriesStepRaw},
		{`up`, 5 * time.Minute, shared.SeriesStepMinute},
		{`up`, 2 * time.Hour, shared.SeriesStepHour},
		{`rate(up[5m])`, time.Hour, shared.SeriesStepMinute},
		{`rate(up[1m])`, time.Hour, shared.SeriesStepRaw},
		{`avg_over_time(up[30d])`, 0, shared.SeriesStepHour},
		{`avg_over_time(up[90d])`, 0, shared.SeriesStepDay},
		{`rate(up[5m])`, 0, shared.SeriesStepRaw},
		{`rate(up[2h])`, 0, shared.SeriesStepMinute},
		{`max_over_time(up[10m:])`, time.Hour, shared.SeriesStepMinute},
		{`count_over_time(up[1h])`, time.Hour, shared.SeriesStepRaw},
		{`sum(sum_over_time(up[1d]))`, 0, shared.SeriesStepRaw},
	} {
		expr, err := ParseExpr(tc.query)
		if err != nil {
			t.Fatal(err)
		}
		got, lookback, _ := readPlan(&memStore{}, expr, t0, t0, tc.step, DefaultLookback)
		if got != tc.want || lookback != max(DefaultLookback, 2*time.Duration(got)*time.Second) {
			t.Fatalf("%s at step %s: got %d (lookback %s), want %d", tc.query, tc.step, got, lookback, tc.want)
		}
	}

	expr, _ := ParseExpr(`rate(up[5m])`)
	got, lookback, notes := readPlan(&memStore{resolution: shared.SeriesStepHour}, expr, t0, t0, time.Minute, DefaultLookback)
	if got != shared.SeriesStepHour || lookback != 2*time.Hour || len(notes) != 1 || !strings.Contains(notes[0], "widen") {
		t.Fatalf("a coarser store must widen the lookback and say why: %d %s %v", got, lookback, notes)
	}
}

func TestEarliestReadFollowsOffsetsAndAtModifiers(t *testing.T) {
	for _, tc := range []struct {
		query  string
		before time.Time
	}{
		{`max_over_time(rate(up[5m])[1h:] @ 1000)`, time.Unix(1000, 0).Add(-time.Hour - 5*time.Minute + time.Second)},
		{`max_over_time((up offset 20d)[1h:] offset 20d)`, t0.Add(-40*24*time.Hour - time.Hour)},
	} {
		expr, err := ParseExpr(tc.query)
		if err != nil {
			t.Fatal(err)
		}
		if got := earliestRead(expr, t0, t0, 0, DefaultLookback); got.After(tc.before) {
			t.Fatalf("%s reads from %s, but needs %s", tc.query, got, tc.before)
		}
	}
}

func TestRangeQueryReadsRollupsForLongSteps(t *testing.T) {
	store := &memStore{points: []memSeries{gauge("queue.depth", nil, 4)}}
	err := Run(context.Background(), Request{Query: `max_over_time(queue_depth[20m])`, Start: t0.Add(20 * time.Minute), End: t0.Add(time.Hour), Step: 10 * time.Minute, Store: store}, func(res Result) error {
		m := res.Value.(promql.Matrix)
		if len(m) != 1 || len(m[0].Floats) != 5 || m[0].Floats[0].F != 4 {
			return fmt.Errorf("got %v", m)
		}
		if res.Step != time.Minute {
			return fmt.Errorf("step %s", res.Step)
		}
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
	if sel := store.selects[0]; sel.StepSeconds != shared.SeriesStepMinute || sel.Pick != shared.SeriesPickMax {
		t.Fatalf("max_over_time must read the bucket maxima: %+v", sel)
	}
}

func TestSeriesAndLabels(t *testing.T) {
	store := &memStore{points: []memSeries{
		gauge("queue.depth", map[string]string{"server_name": "a"}, 1),
		gauge("queue.depth", map[string]string{"server_name": "b"}, 1),
		gauge("cpu", map[string]string{"host.name": "h"}, 1),
	}}
	req := SeriesRequest{Store: store, Start: t0, End: t0.Add(time.Hour)}
	names, _, err := LabelValues(context.Background(), req, model.MetricNameLabel)
	if err != nil || strings.Join(names, ",") != "cpu,queue.depth" {
		t.Fatalf("%v %v", names, err)
	}
	labelNames, _, err := LabelNames(context.Background(), req)
	if err != nil || strings.Join(labelNames, ",") != "__name__,host.name,server_name" {
		t.Fatalf("%v %v", labelNames, err)
	}
	ms, _ := ParseMatchers(`queue_depth`)
	req.Matchers = [][]*labels.Matcher{ms}
	series, _, err := Series(context.Background(), req)
	if err != nil || len(series) != 2 || series[0].Get("server_name") != "a" {
		t.Fatalf("%v %v", series, err)
	}
}

func TestALabelLookupPastTheSeriesLimitIsCutShortWithAWarning(t *testing.T) {
	defer func(limit int) { maxMetadataSeries = limit }(maxMetadataSeries)
	maxMetadataSeries = 2
	store := &memStore{points: []memSeries{
		gauge("queue.depth", map[string]string{"server_name": "a"}, 1),
		gauge("queue.depth", map[string]string{"server_name": "b"}, 1),
		gauge("queue.depth", map[string]string{"server_name": "c"}, 1),
	}}
	values, warnings, err := LabelValues(context.Background(), SeriesRequest{Store: store, Start: t0, End: t0.Add(time.Hour)}, "server_name")
	if err != nil {
		t.Fatal(err)
	}
	if strings.Join(values, ",") != "a,b" || len(warnings) != 1 || !strings.Contains(warnings[0], "more than 2 series") {
		t.Fatalf("values %v, warnings %v", values, warnings)
	}
}

func TestAStoredNameWinsOverOneThatOnlyEscapesToIt(t *testing.T) {
	store := &memStore{points: []memSeries{gauge("a.b", nil, 1), gauge("a_b", nil, 2)}}
	v := instant(t, store, `a_b`, t0.Add(time.Minute), nil)
	if len(v) != 1 || v[0].F != 2 {
		t.Fatalf("a_b must read the metric named a_b only: %v", v)
	}
	v = instant(t, store, `{"a.b"}`, t0.Add(time.Minute), nil)
	if len(v) != 1 || v[0].F != 1 {
		t.Fatalf("got %v", v)
	}
}

func TestATagSpelledLikeTheLabelWinsOverOneThatEscapesToIt(t *testing.T) {
	store := &memStore{points: []memSeries{gauge("m", map[string]string{"host.name": "dot", "host_name": "under"}, 1)}}
	for range 20 {
		if v := instant(t, store, `m{host_name="under"}`, t0.Add(time.Minute), nil); len(v) != 1 {
			t.Fatalf("got %v", v)
		}
		if v := instant(t, store, `m{host_name="dot"}`, t0.Add(time.Minute), nil); len(v) != 0 {
			t.Fatalf("got %v", v)
		}
	}
}

func TestLabelValuesOfAnEscapedLabel(t *testing.T) {
	store := &memStore{points: []memSeries{gauge("cpu", map[string]string{"host.name": "h"}, 1)}}
	values, _, err := LabelValues(context.Background(), SeriesRequest{Store: store, Start: t0, End: t0.Add(time.Hour)}, "host_name")
	if err != nil || strings.Join(values, ",") != "h" {
		t.Fatalf("%v %v", values, err)
	}
}

func TestCountingFunctionsCountStoredSamples(t *testing.T) {
	store := &memStore{points: []memSeries{gauge("queue.depth", nil, 2)}}
	v := instant(t, store, `count_over_time(queue_depth[10m])`, t0.Add(30*time.Minute), nil)
	if len(v) != 1 || v[0].F != 60 {
		t.Fatalf("count_over_time must count every sample, not rollup buckets: %v", v)
	}
	v = instant(t, store, `sum_over_time(queue_depth[10m])`, t0.Add(30*time.Minute), nil)
	if len(v) != 1 || v[0].F != 120 {
		t.Fatalf("got %v", v)
	}
}
