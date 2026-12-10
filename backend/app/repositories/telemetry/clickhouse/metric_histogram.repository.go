//go:build telemetry_ch

package clickhouse

import (
	"context"
	"fmt"
	"slices"
	"strings"
	"time"

	"github.com/ClickHouse/clickhouse-go/v2/lib/driver"
	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/chdb"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
)

type metricHistogramRepository struct{}

const maxExemplarRows = 50

var histogramInsert = "INSERT INTO metric_histograms (project_id, name, recorded_at, " + strings.Join(shared.HistogramDimensionColumnOrder, ", ") + ", tags, cnt, total, min_val, max_val, zero_cnt, buckets, weight_squares)"

// InsertCells writes one row per cell. Rows of the same cell, from another flush or
// another instance, are merged by the table engine, and the hourly and daily rollups
// are filled by materialized views on this insert.
func (r *metricHistogramRepository) InsertCells(ctx context.Context, cells []shared.MetricHistogramCell) error {
	if len(cells) == 0 {
		return nil
	}
	return chdb.SendBatch(ctx, histogramInsert, metricHistogramsPartition, func(batch driver.Batch) error {
		var sorted chdb.SortedMap
		for _, cell := range cells {
			columns, tags := shared.SplitHistogramDims(cell.Dims)
			indexes, counts := cell.Hist.BucketArrays()
			values := make([]any, 0, len(columns)+10)
			values = append(values, cell.ProjectId, cell.Name, cell.RecordedAt.UTC())
			for _, column := range columns {
				values = append(values, column)
			}
			values = append(values, sorted.Of(tags), cell.Hist.Count, cell.Hist.Sum, cell.Hist.Min, cell.Hist.Max, cell.Hist.Zero, []any{indexes, counts}, cell.Hist.WeightSquareSum())
			if err := batch.Append(values...); err != nil {
				return err
			}
		}
		return nil
	})
}

const (
	histogramMinuteTTL = 7 * 24 * time.Hour
	histogramHourTTL   = 90 * 24 * time.Hour
)

// histogramTable picks the rollup, and says its grain in seconds. A long range reads a
// coarser table to stay fast, and so does a range that starts before a finer table's
// TTL (minutes are kept 7 days, hours 90 days, days 2 years): a 24 hour chunk of an
// SLO backfill three weeks back would find the minute table empty and count the day
// as having no events.
func histogramTable(from, to time.Time) (string, int) {
	span, age := to.Sub(from), time.Since(from)
	switch {
	case span <= 72*time.Hour && age < histogramMinuteTTL:
		return "metric_histograms", 60
	case span <= 60*24*time.Hour && age < histogramHourTTL:
		return "metric_histograms_1h", 3600
	default:
		return "metric_histograms_1d", 86400
	}
}

func histogramDimExpr(key string, args *[]any) string {
	if column, ok := shared.HistogramDimensionColumns[key]; ok {
		return column
	}
	*args = append(*args, key)
	return "tags[?]"
}

func histogramFilters(filters map[string]string, args *[]any) string {
	var clause strings.Builder
	for _, key := range shared.SortedKeys(filters) {
		clause.WriteString(" AND " + histogramDimExpr(key, args) + " = ?")
		*args = append(*args, filters[key])
	}
	return clause.String()
}

func (r *metricHistogramRepository) Query(ctx context.Context, projectId uuid.UUID, name string, from, to time.Time, intervalMinutes int, tagFilters map[string]string, groupBy []string, maxGroups int) (map[string][]shared.HistogramSeriesPoint, bool, error) {
	if intervalMinutes < 1 {
		intervalMinutes = 1
	}
	// Nearly every read has fewer groups than the cap, so the plain query runs first. Only when it comes back
	// with more is the read repeated for the groups with the most observations: cut off as it is, by key, a
	// breakdown would show the first pages of the alphabet instead of the busiest ones.
	series, err := r.querySeries(ctx, projectId, name, from, to, intervalMinutes, tagFilters, groupBy, maxGroups, false)
	if err != nil {
		return nil, false, err
	}
	if len(groupBy) > 0 && maxGroups > 0 && series.GroupCount() > maxGroups {
		if series, err = r.querySeries(ctx, projectId, name, from, to, intervalMinutes, tagFilters, groupBy, maxGroups, true); err != nil {
			return nil, false, err
		}
	}
	result := series.Result()
	return result, series.Truncated, nil
}

func (r *metricHistogramRepository) querySeries(ctx context.Context, projectId uuid.UUID, name string, from, to time.Time, intervalMinutes int, tagFilters map[string]string, groupBy []string, maxGroups int, busiest bool) (*shared.HistogramSeries, error) {
	var groupArgs []any
	groupExpr := "''"
	if len(groupBy) > 0 {
		parts := make([]string, len(groupBy))
		for i, key := range groupBy {
			parts[i] = histogramDimExpr(key, &groupArgs)
		}
		groupExpr = strings.Join(parts, " || '"+shared.GroupKeySeparator+"' || ")
	}
	table, grain := histogramTable(from, to)
	whereArgs := []any{projectId, name, from.UTC(), to.UTC()}
	where := " WHERE project_id = ? AND name = ? AND recorded_at >= ? AND recorded_at <= ?" + histogramFilters(tagFilters, &whereArgs)

	query := "SELECT " + epochBucket("recorded_at", intervalMinutes*60) + " AS bucket, " + groupExpr + " AS group_key, " +
		"sum(cnt), sum(total), min(min_val), max(max_val), sum(zero_cnt), (sumMap(buckets.1, buckets.2) AS merged).1, merged.2, sum(if(weight_squares > 0, weight_squares, cnt * 1000)) " +
		"FROM " + table + where
	args := append(append([]any{}, groupArgs...), whereArgs...)
	if busiest {
		// One more than asked for, so the caller learns there were more.
		query += " AND (" + groupExpr + ") IN (SELECT " + groupExpr + " AS top_key FROM " + table + where +
			fmt.Sprintf(" GROUP BY top_key ORDER BY sum(cnt) DESC, top_key ASC LIMIT %d)", maxGroups+1)
		args = append(append(append(args, groupArgs...), groupArgs...), whereArgs...)
	}
	query += " GROUP BY bucket, group_key ORDER BY group_key ASC, bucket ASC"
	if len(groupBy) > 0 && maxGroups > 0 {
		query += fmt.Sprintf(" LIMIT %d", shared.TimeSeriesRowLimit(maxGroups))
	}

	rows, err := chdb.Conn.Query(ctx, query, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	series := shared.NewHistogramSeries(intervalMinutes, groupBy, maxGroups)
	for rows.Next() {
		var bucket int64
		var groupKey string
		var indexes []int32
		var counts []float64
		h := shared.NewHistogram()
		if err := rows.Scan(&bucket, &groupKey, &h.Count, &h.Sum, &h.Min, &h.Max, &h.Zero, &indexes, &counts, &h.WeightSquares); err != nil {
			return nil, err
		}
		for i, index := range indexes {
			if i < len(counts) {
				h.Buckets[index] = counts[i]
			}
		}
		switch {
		case len(groupBy) == 0:
			groupKey = "__all__"
		case groupKey == "":
			groupKey = "(empty)"
		}
		series.AddGrain(time.Unix(bucket, 0).UTC(), groupKey, h, grain)
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	return series, nil
}

func histogramMatchers(matchers []shared.TagMatcher, args *[]any) string {
	var clause strings.Builder
	for _, m := range matchers {
		expr := histogramDimExpr(m.Key, args)
		switch m.Type {
		case shared.TagEqual:
			clause.WriteString(" AND " + expr + " = ?")
			*args = append(*args, m.Value)
		case shared.TagNotEqual:
			clause.WriteString(" AND " + expr + " != ?")
			*args = append(*args, m.Value)
		case shared.TagRegexp:
			clause.WriteString(" AND match(" + expr + ", ?)")
			*args = append(*args, m.AnchoredPattern())
		case shared.TagNotRegexp:
			clause.WriteString(" AND NOT match(" + expr + ", ?)")
			*args = append(*args, m.AnchoredPattern())
		}
	}
	return clause.String()
}

// QueryGroups is Query with exact group identities: each GroupBy value is its own
// column, and the matchers are part of the WHERE clause, so the busiest groups are
// chosen among the matching ones. Keep is applied to the groups read.
func (r *metricHistogramRepository) QueryGroups(ctx context.Context, projectId uuid.UUID, sel shared.HistogramGroupSelect) ([]shared.HistogramGroup, bool, error) {
	if sel.IntervalMinutes < 1 {
		sel.IntervalMinutes = 1
	}
	series, err := r.queryGroups(ctx, projectId, sel, false)
	if err != nil {
		return nil, false, err
	}
	if len(sel.GroupBy) > 0 && sel.MaxGroups > 0 && series.GroupCount() > sel.MaxGroups {
		if series, err = r.queryGroups(ctx, projectId, sel, true); err != nil {
			return nil, false, err
		}
	}
	groups := shared.HistogramGroups(series.Result(), sel.GroupBy)
	if sel.Keep != nil {
		groups = slices.DeleteFunc(groups, func(g shared.HistogramGroup) bool { return !sel.Keep(g.Tags) })
	}
	return groups, series.Truncated, nil
}

func (r *metricHistogramRepository) queryGroups(ctx context.Context, projectId uuid.UUID, sel shared.HistogramGroupSelect, busiest bool) (*shared.HistogramSeries, error) {
	var groupArgs []any
	exprs := make([]string, len(sel.GroupBy))
	selected, topSelected, aliases, topAliases := "", make([]string, len(sel.GroupBy)), make([]string, len(sel.GroupBy)), make([]string, len(sel.GroupBy))
	for i, key := range sel.GroupBy {
		exprs[i] = histogramDimExpr(key, &groupArgs)
		aliases[i] = fmt.Sprintf("g%d", i)
		topAliases[i] = fmt.Sprintf("k%d", i)
		topSelected[i] = exprs[i] + " AS " + topAliases[i]
		selected += ", " + exprs[i] + " AS " + aliases[i]
	}
	table, grain := histogramTable(sel.From, sel.To)
	whereArgs := []any{projectId, sel.Name, sel.From.UTC(), sel.To.UTC()}
	where := " WHERE project_id = ? AND name = ? AND recorded_at >= ? AND recorded_at <= ?" + histogramMatchers(sel.Matchers, &whereArgs)

	query := "SELECT " + epochBucket("recorded_at", sel.IntervalMinutes*60) + " AS bucket" + selected + ", " +
		"sum(cnt), sum(total), min(min_val), max(max_val), sum(zero_cnt), (sumMap(buckets.1, buckets.2) AS merged).1, merged.2, sum(if(weight_squares > 0, weight_squares, cnt * 1000)) " +
		"FROM " + table + where
	args := append(append([]any{}, groupArgs...), whereArgs...)
	if busiest {
		// One more than asked for, so the caller learns there were more.
		query += " AND (" + strings.Join(exprs, ", ") + ") IN (SELECT " + strings.Join(topSelected, ", ") + " FROM " + table + where +
			" GROUP BY " + strings.Join(topAliases, ", ") + " ORDER BY sum(cnt) DESC, " + strings.Join(topAliases, " ASC, ") + " ASC" +
			fmt.Sprintf(" LIMIT %d)", sel.MaxGroups+1)
		args = append(append(append(args, groupArgs...), groupArgs...), whereArgs...)
	}
	query += " GROUP BY " + strings.Join(append([]string{"bucket"}, aliases...), ", ") + " ORDER BY "
	for _, alias := range aliases {
		query += alias + " ASC, "
	}
	query += "bucket ASC"
	if len(sel.GroupBy) > 0 && sel.MaxGroups > 0 {
		query += fmt.Sprintf(" LIMIT %d", shared.TimeSeriesRowLimit(sel.MaxGroups))
	}

	rows, err := chdb.Conn.Query(ctx, query, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	series := shared.NewHistogramSeries(sel.IntervalMinutes, sel.GroupBy, sel.MaxGroups)
	for rows.Next() {
		var bucket int64
		values := make([]string, len(sel.GroupBy))
		var indexes []int32
		var counts []float64
		h := shared.NewHistogram()
		dest := []any{&bucket}
		for i := range values {
			dest = append(dest, &values[i])
		}
		dest = append(dest, &h.Count, &h.Sum, &h.Min, &h.Max, &h.Zero, &indexes, &counts, &h.WeightSquares)
		if err := rows.Scan(dest...); err != nil {
			return nil, err
		}
		for i, index := range indexes {
			if i < len(counts) {
				h.Buckets[index] = counts[i]
			}
		}
		series.AddGrain(time.Unix(bucket, 0).UTC(), shared.HistogramGroupIdentity(values), h, grain)
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	return series, nil
}

func (r *metricHistogramRepository) Discover(ctx context.Context, projectId uuid.UUID, from, to time.Time) ([]models.DiscoveredMetric, error) {
	flags := make([]string, len(shared.HistogramDimensionColumnOrder))
	for i, column := range shared.HistogramDimensionColumnOrder {
		flags[i] = "max(" + column + " != '')"
	}
	rows, err := chdb.Conn.Query(ctx,
		"SELECT name, groupUniqArrayArray(mapKeys(tags)), "+strings.Join(flags, ", ")+
			" FROM metric_histograms_1h WHERE project_id = ? AND recorded_at >= ? AND recorded_at <= ? GROUP BY name",
		projectId, from.UTC().Truncate(time.Hour), to.UTC())
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	columnKeys := make(map[string]string, len(shared.HistogramDimensionColumns))
	for key, column := range shared.HistogramDimensionColumns {
		columnKeys[column] = key
	}
	keys := make(map[string]map[string]struct{})
	for rows.Next() {
		var name string
		var tagKeys []string
		present := make([]uint8, len(flags))
		targets := []any{&name, &tagKeys}
		for i := range present {
			targets = append(targets, &present[i])
		}
		if err := rows.Scan(targets...); err != nil {
			return nil, err
		}
		keys[name] = make(map[string]struct{})
		for _, key := range tagKeys {
			keys[name][key] = struct{}{}
		}
		for i, column := range shared.HistogramDimensionColumnOrder {
			if present[i] != 0 {
				keys[name][columnKeys[column]] = struct{}{}
			}
		}
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	return shared.DiscoveredHistogramMetrics(keys), nil
}

func (r *metricHistogramRepository) DiscoverTagValues(ctx context.Context, projectId uuid.UUID, name, key string, from, to time.Time) ([]string, error) {
	var args []any
	expr := histogramDimExpr(key, &args)
	args = append(args, projectId, name, from.UTC().Truncate(time.Hour), to.UTC())
	rows, err := chdb.Conn.Query(ctx,
		"SELECT DISTINCT "+expr+" AS v FROM metric_histograms_1h WHERE project_id = ? AND name = ? AND recorded_at >= ? AND recorded_at <= ? AND v != '' ORDER BY v ASC LIMIT 1000", args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	values := []string{}
	for rows.Next() {
		var value string
		if err := rows.Scan(&value); err != nil {
			return nil, err
		}
		values = append(values, value)
	}
	return values, rows.Err()
}

func (r *metricHistogramRepository) InsertExemplars(ctx context.Context, exemplars []shared.MetricExemplar) error {
	if len(exemplars) == 0 {
		return nil
	}
	return chdb.SendBatch(ctx, "INSERT INTO metric_exemplars (project_id, name, recorded_at, dims, value, session_id, target)", metricExemplarsPartition, func(batch driver.Batch) error {
		for _, e := range exemplars {
			dims := e.Dims
			if dims == nil {
				dims = map[string]string{}
			}
			if err := batch.Append(e.ProjectId, e.Name, e.RecordedAt.UTC(), dims, e.Value, e.SessionId, e.Target); err != nil {
				return err
			}
		}
		return nil
	})
}

func (r *metricHistogramRepository) FindExemplars(ctx context.Context, projectId uuid.UUID, name string, from, to time.Time, tagFilters map[string]string, limit int) ([]shared.MetricExemplar, error) {
	if limit <= 0 || limit > maxExemplarRows {
		limit = maxExemplarRows
	}
	args := []any{projectId, name, from.UTC(), to.UTC()}
	var filter strings.Builder
	for _, key := range shared.SortedKeys(tagFilters) {
		filter.WriteString(" AND dims[?] = ?")
		args = append(args, key, tagFilters[key])
	}
	rows, err := chdb.Conn.Query(ctx,
		"SELECT recorded_at, dims, value, session_id, target FROM metric_exemplars WHERE project_id = ? AND name = ? AND recorded_at >= ? AND recorded_at <= ?"+
			filter.String()+fmt.Sprintf(" ORDER BY value DESC LIMIT %d", limit), args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	exemplars := []shared.MetricExemplar{}
	for rows.Next() {
		e := shared.MetricExemplar{ProjectId: projectId, Name: name}
		if err := rows.Scan(&e.RecordedAt, &e.Dims, &e.Value, &e.SessionId, &e.Target); err != nil {
			return nil, err
		}
		exemplars = append(exemplars, e)
	}
	return exemplars, rows.Err()
}

// HotSeries returns the series of every metric that has at least minSeries of them
// since from, at most limit series each, from the hourly rollup: it holds what every
// instance wrote, and a day of it is a small read. Tags are compared sorted: rows from
// before tags were written in key order hold one series under several key orders.
func (r *metricHistogramRepository) HotSeries(ctx context.Context, from time.Time, minSeries, limit int) ([]shared.MetricSeriesSet, error) {
	dimensions := strings.Join(shared.HistogramDimensionColumnOrder, ", ")
	from = from.UTC().Truncate(time.Hour)
	rows, err := chdb.Conn.Query(ctx,
		"SELECT project_id, name FROM metric_histograms_1h WHERE recorded_at >= ? GROUP BY project_id, name HAVING uniq("+dimensions+", mapSort(tags)) >= ?"+
			fmt.Sprintf(" LIMIT %d", shared.MaxHotSeriesMetrics), from, uint64(minSeries))
	if err != nil {
		return nil, err
	}
	var sets []shared.MetricSeriesSet
	for rows.Next() {
		var set shared.MetricSeriesSet
		if err := rows.Scan(&set.ProjectId, &set.Name); err != nil {
			rows.Close()
			return nil, err
		}
		sets = append(sets, set)
	}
	rows.Close()
	if err := rows.Err(); err != nil {
		return nil, err
	}
	for i := range sets {
		series, err := chdb.Conn.Query(ctx,
			"SELECT DISTINCT "+dimensions+", mapSort(tags) FROM metric_histograms_1h WHERE project_id = ? AND name = ? AND recorded_at >= ?"+fmt.Sprintf(" LIMIT %d", limit),
			sets[i].ProjectId, sets[i].Name, from)
		if err != nil {
			return nil, err
		}
		for series.Next() {
			columns := make([]string, len(shared.HistogramDimensionColumnOrder))
			var tags map[string]string
			dest := make([]any, 0, len(columns)+1)
			for c := range columns {
				dest = append(dest, &columns[c])
			}
			if err := series.Scan(append(dest, &tags)...); err != nil {
				series.Close()
				return nil, err
			}
			sets[i].Dims = append(sets[i].Dims, shared.JoinHistogramDims(columns, tags))
		}
		series.Close()
		if err := series.Err(); err != nil {
			return nil, err
		}
	}
	return sets, nil
}

// Compact does nothing here: the table engine merges rows of a cell, and the rollup
// tables are what long ranges read.
func (r *metricHistogramRepository) Compact(ctx context.Context, cutoff time.Time) (int, error) {
	return 0, nil
}

var MetricHistogramRepository = &metricHistogramRepository{}
