package promquery

import (
	"context"
	"errors"
	"math"
	"sort"
	"strings"
	"testing"
	"time"

	"github.com/prometheus/common/model"

	"github.com/google/uuid"
	"github.com/prometheus/prometheus/model/labels"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
)

// cappedStore keeps the busiest maxGroups histogram groups, as the repositories do,
// and reads with exact group identities when its HistogramGroups is used.
type cappedStore struct {
	*memStore
	maxGroups int
}

func (c *cappedStore) cap(n int) int {
	if c.maxGroups > 0 && (n <= 0 || c.maxGroups < n) {
		return c.maxGroups
	}
	return n
}

func busiest(counts map[string]float64, n int) (map[string]bool, bool) {
	keys := make([]string, 0, len(counts))
	for k := range counts {
		keys = append(keys, k)
	}
	sort.Slice(keys, func(i, j int) bool {
		if counts[keys[i]] != counts[keys[j]] {
			return counts[keys[i]] > counts[keys[j]]
		}
		return keys[i] < keys[j]
	})
	truncated := n > 0 && len(keys) > n
	if truncated {
		keys = keys[:n]
	}
	kept := map[string]bool{}
	for _, k := range keys {
		kept[k] = true
	}
	return kept, truncated
}

func (c *cappedStore) HistogramGroups(_ context.Context, _ uuid.UUID, sel shared.HistogramGroupSelect) ([]shared.HistogramGroup, bool, error) {
	matches, err := shared.CompileTagMatchers(sel.Matchers)
	if err != nil {
		return nil, false, err
	}
	interval := time.Duration(sel.IntervalMinutes) * time.Minute
	byIdentity := map[string][]shared.HistogramSeriesPoint{}
	counts := map[string]float64{}
	for _, h := range c.histograms {
		if h.name != sel.Name || h.at.Before(sel.From) || h.at.After(sel.To) || !matches(h.tags) {
			continue
		}
		values := make([]string, len(sel.GroupBy))
		tags := map[string]string{}
		for i, k := range sel.GroupBy {
			values[i] = h.tags[k]
			tags[k] = h.tags[k]
		}
		if sel.Keep != nil && !sel.Keep(tags) {
			continue
		}
		id := shared.HistogramGroupIdentity(values)
		byIdentity[id] = append(byIdentity[id], shared.HistogramSeriesPoint{Timestamp: h.at.Truncate(interval), Hist: h.hist, GrainSeconds: 60})
		counts[id] += h.hist.Count
	}
	kept, truncated := busiest(counts, c.cap(sel.MaxGroups))
	for id := range byIdentity {
		if !kept[id] {
			delete(byIdentity, id)
		}
	}
	return shared.HistogramGroups(byIdentity, sel.GroupBy), truncated, nil
}

func observed(n int) *shared.Histogram {
	h := shared.NewHistogram()
	for i := 0; i < n; i++ {
		h.Observe(10, 1)
	}
	return h
}

// A label value the repository shows as "(empty)", or one holding the separator of
// its group keys, is read as the series it is.
func TestHistogramGroupsKeepExactTagValues(t *testing.T) {
	store := &cappedStore{memStore: &memStore{}}
	for minute := 0; minute < 10; minute++ {
		at := t0.Add(time.Duration(minute) * time.Minute)
		for _, tags := range []map[string]string{
			{"a": "(empty)"},
			{"a": "x" + shared.GroupKeySeparator, "b": "y"},
			{"a": "x", "b": shared.GroupKeySeparator + "y"},
		} {
			store.histograms = append(store.histograms, memHistogram{name: "lat", tags: tags, at: at, hist: observed(1)})
		}
	}
	v := instant(t, store, `increase(lat[10m])`, t0.Add(10*time.Minute), nil)
	got := map[string]bool{}
	for _, s := range v {
		got[s.Metric.Get("a")+"|"+s.Metric.Get("b")] = true
	}
	for _, want := range []string{"(empty)|", "x" + shared.GroupKeySeparator + "|y", "x|" + shared.GroupKeySeparator + "y"} {
		if !got[want] {
			t.Fatalf("missing series %q in %v", want, v)
		}
	}
	if len(v) != 3 {
		t.Fatalf("three series: %v", v)
	}
}

// With more groups than a read keeps, the busiest are chosen among the ones the
// selector matches.
func TestHistogramMatchersApplyBeforeTheBusiestGroupsAreChosen(t *testing.T) {
	store := &cappedStore{memStore: &memStore{}, maxGroups: 1}
	for minute := 0; minute < 10; minute++ {
		at := t0.Add(time.Duration(minute) * time.Minute)
		for i, host := range []string{"busy-1", "busy-2", "target"} {
			store.histograms = append(store.histograms, memHistogram{name: "lat", tags: map[string]string{"host": host}, at: at, hist: observed(10 * (3 - i))})
		}
	}
	for _, query := range []string{
		`increase(lat{host=~"tar.*"}[10m])`,
		`increase(lat{host!~"busy-.*"}[10m])`,
		`increase(lat{host!="busy-1", host!="busy-2"}[10m])`,
	} {
		v := instant(t, store, query, t0.Add(10*time.Minute), nil)
		if len(v) != 1 || v[0].Metric.Get("host") != "target" {
			t.Fatalf("%s: %v", query, v)
		}
	}
}

// Samples of series a regexp matcher drops were read all the same, and count
// against what the query may read.
func TestDroppedSeriesAreChargedToTheReadBudget(t *testing.T) {
	defer func(limit int) { maxSamplesRead = limit }(maxSamplesRead)
	store := &memStore{points: []memSeries{
		gauge("a", map[string]string{"zone": "keep"}, 1),
		gauge("a", map[string]string{"zone": "drop-1"}, 1),
		gauge("a", map[string]string{"zone": "drop-2"}, 1),
		gauge("a", map[string]string{"zone": "drop-3"}, 1),
		gauge("b", nil, 1),
	}}
	query := `count(a{zone=~"keep"}) + count(b)`
	at := t0.Add(30 * time.Minute)
	instant(t, store, `count(b)`, at, nil)
	rows, _ := store.SelectSeries(context.Background(), uuid.Nil, store.selects[0])
	samples := len(rows[0].Samples)
	if samples == 0 {
		t.Fatal("no samples read")
	}
	// a reads four series and keeps one; with b that is five series read, more than
	// four and a half allow, though only two are kept.
	maxSamplesRead = samples*4 + samples/2
	err := Run(context.Background(), Request{Query: query, Start: at, End: at, Store: store}, func(Result) error { return nil })
	var limit *LimitError
	if !errors.As(err, &limit) {
		t.Fatalf("want a LimitError, got %v", err)
	}
}

// Two counters shown as one series add up by their increases, so one of them
// restarting does not hide behind the other's growth.
func TestJoinedCountersKeepEachOnesReset(t *testing.T) {
	restarted := memSeries{name: "http.server.requests", tags: map[string]string{"zone": ""}}
	steady := memSeries{name: "http.server.requests"}
	for i := 0; i <= 360; i++ {
		at := t0.Add(time.Duration(i) * 10 * time.Second).UnixMilli()
		// 1/s, restarting from zero at 30 minutes.
		v := float64(i * 10)
		if i >= 180 {
			v = float64((i - 180) * 10)
		}
		restarted.samples = append(restarted.samples, shared.SeriesSample{T: at, V: v + 1000*boolFloat(i < 180)})
		steady.samples = append(steady.samples, shared.SeriesSample{T: at, V: float64(i * 20)})
	}
	store := &memStore{points: []memSeries{restarted, steady}}
	v := instant(t, store, `rate(http_server_requests[10m])`, t0.Add(35*time.Minute), nil)
	// The restarted counter loses the ten seconds before its restart.
	if len(v) != 1 || math.Abs(v[0].F-3) > 0.02 {
		t.Fatalf("1/s plus 2/s across the reset: %v", v)
	}
}

func boolFloat(b bool) float64 {
	if b {
		return 1
	}
	return 0
}

// Joining many series costs time in their samples, not in samples times series:
// two thousand series take about as long as two with as many samples.
func TestJoiningManySeriesIsLinearInTheirSamples(t *testing.T) {
	const samples = 1_000_000
	lset := labels.FromStrings(model.MetricNameLabel, "c")
	counters := func(members int) []*series {
		all := make([]*series, members)
		perMember := samples / members
		for m := range all {
			s := &series{lset: lset, counter: true, floats: make([]shared.SeriesSample, perMember)}
			for i := range s.floats {
				s.floats[i] = shared.SeriesSample{T: int64(i*members + m), V: float64(i)}
			}
			all[m] = s
		}
		return all
	}
	join := func(all []*series) time.Duration {
		start := time.Now()
		out, err := mergeDuplicateSeries(context.Background(), all, shared.SeriesPickAvg, false)
		if err != nil {
			t.Fatal(err)
		}
		if len(out) != 1 || len(out[0].floats) != samples {
			t.Fatalf("one series of every sample: %d", len(out))
		}
		perMember := samples / len(all)
		if last := out[0].floats[samples-1].V; last != float64(len(all)*(perMember-1)) {
			t.Fatalf("the joined counter ends at the sum of the last values: %v", last)
		}
		return time.Since(start)
	}
	few, many := join(counters(2)), join(counters(2000))
	if many > 10*few+100*time.Millisecond {
		t.Fatalf("joining 2000 series took %s, two series of as many samples %s", many, few)
	}

	cancelled, stop := context.WithCancel(context.Background())
	stop()
	if _, err := mergeDuplicateSeries(cancelled, counters(2), shared.SeriesPickAvg, false); !errors.Is(err, context.Canceled) {
		t.Fatalf("a cancelled query stops the join: %v", err)
	}
}

// A lookup that stops at the series limit before regexp matchers are applied says
// so, even when few of the series it saw match.
func TestALabelLookupCutShortBeforeMatchingWarns(t *testing.T) {
	defer func(limit int) { maxMetadataSeries = limit }(maxMetadataSeries)
	maxMetadataSeries = 2
	store := &memStore{points: []memSeries{
		gauge("queue.depth", map[string]string{"server_name": "a"}, 1),
		gauge("queue.depth", map[string]string{"server_name": "b"}, 1),
		gauge("queue.depth", map[string]string{"server_name": "c"}, 1),
		gauge("queue.depth", map[string]string{"server_name": "d"}, 1),
	}}
	ms, _ := ParseMatchers(`queue_depth{server_name=~"d"}`)
	_, warnings, err := LabelValues(context.Background(), SeriesRequest{Store: store, Start: t0, End: t0.Add(time.Hour), Matchers: [][]*labels.Matcher{ms}}, "server_name")
	if err != nil {
		t.Fatal(err)
	}
	if len(warnings) != 1 || !strings.Contains(warnings[0], "stopped after 2 series") {
		t.Fatalf("warnings %v", warnings)
	}
}

// timedStore lists the metrics with a sample inside the range asked.
type timedStore struct{ *memStore }

func (s timedStore) MetricNames(_ context.Context, _ uuid.UUID, from, to time.Time) ([]string, error) {
	seen := map[string]bool{}
	var out []string
	for _, series := range s.points {
		for _, p := range series.samples {
			if p.T >= from.UnixMilli() && p.T <= to.UnixMilli() && !seen[series.name] {
				seen[series.name] = true
				out = append(out, series.name)
			}
		}
	}
	sort.Strings(out)
	return out, nil
}

// A metric whose only sample is in the step a read reaches back for is found.
func TestPointNamesAreLookedUpWhereTheReadStarts(t *testing.T) {
	at := t0.Add(150 * time.Minute)
	store := timedStore{&memStore{
		points:     []memSeries{{name: "queue.depth", samples: []shared.SeriesSample{{T: t0.Add(10 * time.Minute).UnixMilli(), V: 4}}}},
		resolution: shared.SeriesStepHour,
	}}
	v := instant(t, store, `queue_depth`, at, nil)
	if len(v) != 1 || v[0].F != 4 {
		t.Fatalf("the hour bucket ending at 13:00 is visible at 14:30: %v", v)
	}
}
