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
