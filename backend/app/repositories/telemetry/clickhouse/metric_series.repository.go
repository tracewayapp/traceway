//go:build telemetry_ch

package clickhouse

import (
	"context"
	"fmt"
	"strings"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/chdb"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
)

// How long each metric_points table keeps its rows (migrations 0034-0036; the day
// rollup has no TTL). A read is served from the finest table that still holds its
// whole range, less a day of margin for parts the TTL has not merged away yet.
var seriesTiers = []struct {
	step  int
	table string
	ttl   time.Duration
}{
	{shared.SeriesStepRaw, "metric_points", 7 * 24 * time.Hour},
	{shared.SeriesStepMinute, "metric_points_1m", 30 * 24 * time.Hour},
	{shared.SeriesStepHour, "metric_points_1h", 365 * 24 * time.Hour},
	{shared.SeriesStepDay, "metric_points_1d", 0},
}

const seriesTierMargin = 24 * time.Hour

// SeriesResolution is the step a read reaching back to oldest is served at when it
// asks for wantStep: the rollup that still holds the range, never finer than asked.
func (r *metricPointRepository) SeriesResolution(oldest time.Time, wantStep int) int {
	age := time.Since(oldest)
	for _, tier := range seriesTiers {
		if tier.step < wantStep {
			continue
		}
		if tier.ttl == 0 || age < tier.ttl-seriesTierMargin {
			return tier.step
		}
	}
	return shared.SeriesStepDay
}

// MetricNames lists the point metrics of a project with a sample in the range. The
// day rollup answers it: it has every name the raw table has, in a few rows a day.
func (r *metricPointRepository) MetricNames(ctx context.Context, projectId uuid.UUID, from, to time.Time) ([]string, error) {
	rows, err := chdb.Conn.Query(ctx,
		"SELECT DISTINCT name FROM metric_points_1d WHERE project_id = ? AND recorded_at >= ? AND recorded_at <= ? ORDER BY name",
		projectId, from.UTC().Add(-24*time.Hour), to.UTC())
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var names []string
	for rows.Next() {
		var name string
		if err := rows.Scan(&name); err != nil {
			return nil, err
		}
		names = append(names, name)
	}
	return names, rows.Err()
}

func (r *metricPointRepository) SelectSeries(ctx context.Context, projectId uuid.UUID, sel shared.SeriesSelect) ([]shared.SeriesSamples, error) {
	if len(sel.Names) == 0 {
		return nil, nil
	}
	table := ""
	for _, tier := range seriesTiers {
		if tier.step == sel.StepSeconds {
			table = tier.table
		}
	}
	if table == "" {
		return nil, shared.ValidSeriesStep(sel.StepSeconds)
	}

	// A rollup row is stamped with the start of its bucket: the bucket holding From
	// starts before it.
	from := sel.From.UTC()
	step := sel.StepSeconds
	if sel.SeriesOnly {
		// Every tier holds every series; the finest one that still covers the range
		// answers with the fewest series from outside it. Raw points are not read:
		// the label endpoints ask often, and the minute rollup is far smaller and
		// only a minute less exact.
		step = r.SeriesResolution(from, shared.SeriesStepMinute)
		for _, tier := range seriesTiers {
			if tier.step == step {
				table = tier.table
			}
		}
	}
	if step > 0 {
		from = from.Truncate(time.Duration(step) * time.Second)
	}
	args := []any{projectId, sel.Names, from, sel.To.UTC()}
	where := " WHERE project_id = ? AND name IN (?) AND recorded_at >= ? AND recorded_at <= ?" + seriesFilterClause(sel.Filters, &args)
	var inner string
	switch {
	case sel.SeriesOnly:
		inner = "SELECT name, mapSort(tags) AS series, toInt64(0) AS ts, 0.0 AS avg_val, 0.0 AS min_val, 0.0 AS max_val FROM " + table + where + " GROUP BY name, series"
	case table == "metric_points":
		inner = "SELECT name, mapSort(tags) AS series, toUnixTimestamp64Milli(recorded_at) AS ts, value AS avg_val, value AS min_val, value AS max_val FROM metric_points" + where
	default:
		inner = "SELECT name, mapSort(tags) AS series, toUnixTimestamp64Milli(recorded_at) AS ts, sumMerge(sum_val) / countMerge(count_val) AS avg_val, minMerge(min_val) AS min_val, maxMerge(max_val) AS max_val FROM " + table + where +
			" GROUP BY name, series, recorded_at"
	}
	if sel.MaxSamples > 0 {
		inner += fmt.Sprintf(" LIMIT %d", sel.MaxSamples+1)
	}
	query := "SELECT name, series, arrayMap(x -> x.1, s), arrayMap(x -> x.2, s), arrayMap(x -> x.3, s), arrayMap(x -> x.4, s) FROM (" +
		"SELECT name, series, arraySort(groupArray((ts, avg_val, min_val, max_val))) AS s FROM (" + inner + ") GROUP BY name, series)"

	rows, err := chdb.Conn.Query(ctx, query, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	var out []shared.SeriesSamples
	total := 0
	for rows.Next() {
		var s shared.SeriesSamples
		var ts []int64
		var avgs, mins, maxes []float64
		if err := rows.Scan(&s.Name, &s.Tags, &ts, &avgs, &mins, &maxes); err != nil {
			return nil, err
		}
		total += len(ts)
		if sel.MaxSamples > 0 && total > sel.MaxSamples && !sel.SeriesOnly {
			return nil, shared.ErrTooManySamples
		}
		s.Samples = make([]shared.SeriesSample, len(ts))
		for i := range ts {
			s.Samples[i] = shared.SeriesSample{T: ts[i], V: sel.SeriesValue(s.Name, avgs[i], mins[i], maxes[i])}
		}
		out = append(out, s)
	}
	return out, rows.Err()
}

// The has() term lets the bloom filter on the map's values skip granules before
// the key pattern is tried.
func seriesFilterClause(filters []shared.SeriesFilter, args *[]any) string {
	var clause strings.Builder
	for _, f := range filters {
		if f.KeyIsExact() {
			clause.WriteString(" AND tags[?] = ?")
			*args = append(*args, f.Key, f.Value)
			continue
		}
		clause.WriteString(" AND has(mapValues(tags), ?) AND arrayExists((k, v) -> k LIKE ? AND v = ?, mapKeys(tags), mapValues(tags))")
		*args = append(*args, f.Value, f.KeyLikePattern(), f.Value)
	}
	return clause.String()
}
