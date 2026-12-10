package telemetry

import (
	"context"
	"errors"
	"sort"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
)

func seriesByHost(t *testing.T, series []shared.SeriesSamples) map[string]shared.SeriesSamples {
	t.Helper()
	out := map[string]shared.SeriesSamples{}
	for _, s := range series {
		out[s.Name+"/"+s.Tags["host.name"]] = s
	}
	return out
}

func TestMetricPointRepository_SelectSeries(t *testing.T) {
	setupTestDB(t)
	testSelectSeries(t)
}

func testSelectSeries(t *testing.T) {
	ctx := context.Background()
	projectId := uuid.New()
	base := time.Now().UTC().Truncate(time.Hour).Add(-2 * time.Hour)

	var points []models.MetricPoint
	for i := 0; i < 12; i++ {
		at := base.Add(time.Duration(i) * 10 * time.Second)
		points = append(points,
			makeMetricPoint(projectId, "http.requests", float64(i), map[string]string{"host.name": "a", "region": "eu"}, at),
			makeMetricPoint(projectId, "http.requests", float64(100+i), map[string]string{"host.name": "b", "region": "us"}, at),
			makeMetricPoint(projectId, "queue.depth", 5, map[string]string{"host.name": "a"}, at),
		)
	}
	points = append(points, makeMetricPoint(uuid.New(), "http.requests", 1, map[string]string{"host.name": "a"}, base))
	if err := MetricPointRepository.InsertAsync(ctx, points); err != nil {
		t.Fatal(err)
	}
	from, to := base.Add(-time.Minute), base.Add(time.Hour)

	names, err := MetricPointRepository.MetricNames(ctx, projectId, from, to)
	if err != nil || len(names) != 2 || names[0] != "http.requests" || names[1] != "queue.depth" {
		t.Fatalf("MetricNames: %v %v", names, err)
	}

	raw, err := MetricPointRepository.SelectSeries(ctx, projectId, shared.SeriesSelect{Names: []string{"http.requests", "queue.depth"}, From: from, To: to})
	if err != nil {
		t.Fatal(err)
	}
	byHost := seriesByHost(t, raw)
	if len(raw) != 3 || len(byHost["http.requests/b"].Samples) != 12 || byHost["http.requests/b"].Tags["region"] != "us" {
		t.Fatalf("raw: %+v", raw)
	}
	samples := byHost["http.requests/a"].Samples
	if !sort.SliceIsSorted(samples, func(i, j int) bool { return samples[i].T < samples[j].T }) || samples[11].V != 11 || samples[0].T != base.UnixMilli() {
		t.Fatalf("raw samples: %+v", samples)
	}

	// An escaped label finds the dotted tag; a plain one only itself.
	filtered, err := MetricPointRepository.SelectSeries(ctx, projectId, shared.SeriesSelect{
		Names: []string{"http.requests"}, From: from, To: to,
		Filters: []shared.SeriesFilter{{Key: "host_name", Value: "b"}, {Key: "region", Value: "us"}},
	})
	if err != nil || len(filtered) != 1 || filtered[0].Tags["host.name"] != "b" {
		t.Fatalf("filtered: %+v %v", filtered, err)
	}

	for _, tc := range []struct {
		counters map[string]bool
		pick     shared.SeriesPick
		want     float64
	}{
		{nil, shared.SeriesPickAvg, 2.5},
		{map[string]bool{"http.requests": true}, shared.SeriesPickAvg, 5},
		{nil, shared.SeriesPickMin, 0},
		{nil, shared.SeriesPickMax, 5},
	} {
		minute, err := MetricPointRepository.SelectSeries(ctx, projectId, shared.SeriesSelect{
			Names: []string{"http.requests"}, From: from, To: to, StepSeconds: shared.SeriesStepMinute,
			Counters: tc.counters, Pick: tc.pick,
			Filters: []shared.SeriesFilter{{Key: "host_name", Value: "a"}},
		})
		if err != nil || len(minute) != 1 || len(minute[0].Samples) != 2 {
			t.Fatalf("minute rollup: %+v %v", minute, err)
		}
		first := minute[0].Samples[0]
		if first.T != base.UnixMilli() || first.V != tc.want {
			t.Fatalf("minute rollup %+v: first bucket %+v, want %v", tc, first, tc.want)
		}
	}

	day, err := MetricPointRepository.SelectSeries(ctx, projectId, shared.SeriesSelect{Names: []string{"http.requests"}, From: from, To: to, StepSeconds: shared.SeriesStepDay})
	if err != nil || len(day) != 2 || len(day[0].Samples) != 1 || day[0].Samples[0].T != base.Truncate(24*time.Hour).UnixMilli() {
		t.Fatalf("day rollup: %+v %v", day, err)
	}

	_, err = MetricPointRepository.SelectSeries(ctx, projectId, shared.SeriesSelect{Names: []string{"http.requests"}, From: from, To: to, MaxSamples: 10})
	if !errors.Is(err, shared.ErrTooManySamples) {
		t.Fatalf("want ErrTooManySamples, got %v", err)
	}

	only, err := MetricPointRepository.SelectSeries(ctx, projectId, shared.SeriesSelect{Names: []string{"http.requests", "queue.depth"}, From: from, To: to, StepSeconds: shared.SeriesStepDay, SeriesOnly: true, MaxSamples: 10})
	if err != nil || len(only) != 3 {
		t.Fatalf("series only must list each series once: %+v %v", only, err)
	}

	// Past the limit a series lookup is cut short, not refused: one series more
	// than asked tells the caller to say so.
	only, err = MetricPointRepository.SelectSeries(ctx, projectId, shared.SeriesSelect{Names: []string{"http.requests", "queue.depth"}, From: from, To: to, StepSeconds: shared.SeriesStepDay, SeriesOnly: true, MaxSamples: 1})
	if err != nil || len(only) != 2 {
		t.Fatalf("series only past the limit: %+v %v", only, err)
	}
}

// Tag keys are matched as stored, case and punctuation included, on every backend.
func TestMetricPointRepository_SelectSeriesOddTagKeys(t *testing.T) {
	setupTestDB(t)
	testSelectSeriesOddTagKeys(t)
}

func testSelectSeriesOddTagKeys(t *testing.T) {
	ctx := context.Background()
	projectId := uuid.New()
	at := time.Now().UTC().Truncate(time.Minute).Add(-time.Hour)
	keys := []string{`q"k`, `a\b`, `a\_b`, `p%q`, "host.name", "HOST.NAME", "x[0]"}
	var points []models.MetricPoint
	for i, key := range keys {
		points = append(points, makeMetricPoint(projectId, "odd", float64(i), map[string]string{key: "v"}, at))
	}
	if err := MetricPointRepository.InsertAsync(ctx, points); err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct {
		filter string
		want   []string
	}{
		{`q"k`, []string{`q"k`}},
		{`a\b`, []string{`a\b`}},
		{`a\_b`, []string{`a\_b`}},
		{`p%q`, []string{`p%q`}},
		{"host_name", []string{"host.name"}},
		{"x[0]", []string{"x[0]"}},
	} {
		got, err := MetricPointRepository.SelectSeries(ctx, projectId, shared.SeriesSelect{
			Names: []string{"odd"}, From: at.Add(-time.Minute), To: at.Add(time.Minute),
			Filters: []shared.SeriesFilter{{Key: tc.filter, Value: "v"}},
		})
		if err != nil {
			t.Fatalf("%s: %v", tc.filter, err)
		}
		var keysFound []string
		for _, s := range got {
			for k := range s.Tags {
				keysFound = append(keysFound, k)
			}
		}
		sort.Strings(keysFound)
		if len(keysFound) != len(tc.want) || keysFound[0] != tc.want[0] {
			t.Fatalf("filter %q found %q, want %q", tc.filter, keysFound, tc.want)
		}
	}
}

// A rollup bucket holds the points up to its end, however close to it they are.
func TestMetricPointRepository_SelectSeriesBucketsAtTheMinuteBoundary(t *testing.T) {
	setupTestDB(t)
	ctx := context.Background()
	projectId := uuid.New()
	minute := time.Now().UTC().Truncate(time.Minute).Add(-time.Hour)
	points := []models.MetricPoint{
		makeMetricPoint(projectId, "edge", 1, nil, minute.Add(time.Minute-100*time.Microsecond)),
		makeMetricPoint(projectId, "edge", 5, nil, minute.Add(time.Minute+100*time.Microsecond)),
	}
	if err := MetricPointRepository.InsertAsync(ctx, points); err != nil {
		t.Fatal(err)
	}
	got, err := MetricPointRepository.SelectSeries(ctx, projectId, shared.SeriesSelect{
		Names: []string{"edge"}, From: minute, To: minute.Add(2 * time.Minute), StepSeconds: shared.SeriesStepMinute,
	})
	if err != nil || len(got) != 1 {
		t.Fatalf("%+v %v", got, err)
	}
	samples := got[0].Samples
	if len(samples) != 2 || samples[0].T != minute.UnixMilli() || samples[0].V != 1 || samples[1].T != minute.Add(time.Minute).UnixMilli() || samples[1].V != 5 {
		t.Fatalf("each point belongs to the minute it was recorded in: %+v", samples)
	}
}

// A series lookup reports the series with a point in the range, not every series
// of the day.
func TestMetricPointRepository_SeriesOnlyKeepsToTheRange(t *testing.T) {
	setupTestDB(t)
	ctx := context.Background()
	projectId := uuid.New()
	now := time.Now().UTC().Truncate(time.Minute)
	points := []models.MetricPoint{
		makeMetricPoint(projectId, "cpu", 1, map[string]string{"host.name": "old"}, now.Add(-3*time.Hour)),
		makeMetricPoint(projectId, "cpu", 1, map[string]string{"host.name": "new"}, now.Add(-10*time.Minute)),
	}
	if err := MetricPointRepository.InsertAsync(ctx, points); err != nil {
		t.Fatal(err)
	}
	got, err := MetricPointRepository.SelectSeries(ctx, projectId, shared.SeriesSelect{
		Names: []string{"cpu"}, From: now.Add(-time.Hour), To: now, StepSeconds: shared.SeriesStepDay, SeriesOnly: true, MaxSamples: 10,
	})
	if err != nil || len(got) != 1 || got[0].Tags["host.name"] != "new" {
		t.Fatalf("only the series inside the hour: %+v %v", got, err)
	}
}

func histogramGroupsByTags(groups []shared.HistogramGroup) map[string]shared.HistogramGroup {
	out := map[string]shared.HistogramGroup{}
	for _, g := range groups {
		out[shared.HistogramGroupIdentity([]string{g.Tags["a"], g.Tags["b"]})] = g
	}
	return out
}

// Groups are told apart by their exact values: a value that reads like the
// placeholder of an empty group, or holds the separator of the display keys.
func TestMetricHistogramRepository_QueryGroupsKeepsExactValues(t *testing.T) {
	setupTestDB(t)
	ctx := context.Background()
	projectId := uuid.New()
	minute := time.Now().UTC().Add(-10 * time.Minute).Truncate(time.Minute)
	var cells []shared.MetricHistogramCell
	for _, dims := range []map[string]string{
		{"a": "(empty)"},
		{},
		{"a": "x" + shared.GroupKeySeparator, "b": "y"},
		{"a": "x", "b": shared.GroupKeySeparator + "y"},
	} {
		h := shared.NewHistogram()
		h.Observe(10, 1)
		cells = append(cells, shared.MetricHistogramCell{ProjectId: projectId, Name: "lat", RecordedAt: minute, Dims: dims, Hist: h})
	}
	if err := MetricHistogramRepository.InsertCells(ctx, cells); err != nil {
		t.Fatal(err)
	}
	groups, truncated, err := MetricHistogramRepository.QueryGroups(ctx, projectId, shared.HistogramGroupSelect{
		Name: "lat", From: minute.Add(-time.Hour), To: minute.Add(time.Hour), IntervalMinutes: 1, GroupBy: []string{"a", "b"}, MaxGroups: 100,
	})
	if err != nil || truncated {
		t.Fatalf("%v %v", err, truncated)
	}
	byTags := histogramGroupsByTags(groups)
	for _, want := range [][]string{{"(empty)", ""}, {"", ""}, {"x" + shared.GroupKeySeparator, "y"}, {"x", shared.GroupKeySeparator + "y"}} {
		g, ok := byTags[shared.HistogramGroupIdentity(want)]
		if !ok || len(g.Points) != 1 || g.Points[0].Hist.Count != 1 {
			t.Fatalf("group %q: %+v (all: %+v)", want, g, groups)
		}
	}
	if len(groups) != 4 {
		t.Fatalf("four groups: %+v", groups)
	}
}

// The busiest groups are chosen among those that match, so a quiet group that is the
// only match is read however many busier ones there are.
func TestMetricHistogramRepository_QueryGroupsMatchesBeforeChoosingTheBusiest(t *testing.T) {
	setupTestDB(t)
	ctx := context.Background()
	projectId := uuid.New()
	minute := time.Now().UTC().Add(-10 * time.Minute).Truncate(time.Minute)
	var cells []shared.MetricHistogramCell
	for i, host := range []string{"busy-1", "busy-2", "busy-3", "target"} {
		h := shared.NewHistogram()
		for n := 0; n < 10*(4-i); n++ {
			h.Observe(10, 1)
		}
		cells = append(cells, shared.MetricHistogramCell{ProjectId: projectId, Name: "lat", RecordedAt: minute, Dims: map[string]string{"a": host}, Hist: h})
	}
	if err := MetricHistogramRepository.InsertCells(ctx, cells); err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct {
		name string
		sel  shared.HistogramGroupSelect
	}{
		{"regexp", shared.HistogramGroupSelect{Matchers: []shared.TagMatcher{{Key: "a", Type: shared.TagRegexp, Value: "tar.*"}}}},
		{"negative", shared.HistogramGroupSelect{Matchers: []shared.TagMatcher{{Key: "a", Type: shared.TagNotRegexp, Value: "busy-.*"}}}},
		{"not equal", shared.HistogramGroupSelect{Matchers: []shared.TagMatcher{
			{Key: "a", Type: shared.TagNotEqual, Value: "busy-1"}, {Key: "a", Type: shared.TagNotEqual, Value: "busy-2"}, {Key: "a", Type: shared.TagNotEqual, Value: "busy-3"},
		}}},
	} {
		sel := tc.sel
		sel.Name, sel.From, sel.To, sel.IntervalMinutes, sel.GroupBy, sel.MaxGroups = "lat", minute.Add(-time.Hour), minute.Add(time.Hour), 1, []string{"a"}, 1
		groups, _, err := MetricHistogramRepository.QueryGroups(ctx, projectId, sel)
		if err != nil || len(groups) != 1 || groups[0].Tags["a"] != "target" {
			t.Fatalf("%s: %+v %v", tc.name, groups, err)
		}
	}
	groups, _, err := MetricHistogramRepository.QueryGroups(ctx, projectId, shared.HistogramGroupSelect{
		Name: "lat", From: minute.Add(-time.Hour), To: minute.Add(time.Hour), IntervalMinutes: 1, GroupBy: []string{"a"}, MaxGroups: 10,
		Keep: func(tags map[string]string) bool { return tags["a"] == "busy-2" },
	})
	if err != nil || len(groups) != 1 || groups[0].Tags["a"] != "busy-2" {
		t.Fatalf("keep: %+v %v", groups, err)
	}
	// A regexp matches the whole value, as in PromQL.
	groups, _, err = MetricHistogramRepository.QueryGroups(ctx, projectId, shared.HistogramGroupSelect{
		Name: "lat", From: minute.Add(-time.Hour), To: minute.Add(time.Hour), IntervalMinutes: 1, GroupBy: []string{"a"}, MaxGroups: 10,
		Matchers: []shared.TagMatcher{{Key: "a", Type: shared.TagRegexp, Value: "arg"}},
	})
	if err != nil || len(groups) != 0 {
		t.Fatalf("an unanchored match must not count: %+v %v", groups, err)
	}
}
