//go:build telemetry_duckdb

package duckdb

import (
	"context"
	"fmt"
	"strings"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/lit/v2"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
)

// SeriesResolution is wantStep: every point is kept until retention removes it, and
// coarser steps are computed on read.
func (r *metricPointRepository) SeriesResolution(_ time.Time, wantStep int) int {
	return wantStep
}

func (r *metricPointRepository) MetricNames(ctx context.Context, projectId uuid.UUID, from, to time.Time) ([]string, error) {
	query, args, err := lit.ParseNamedQuery(db.Driver,
		"SELECT DISTINCT name FROM metric_points WHERE project_id = :project_id AND recorded_at >= :from AND recorded_at <= :to ORDER BY name",
		lit.P{"project_id": projectId, "from": from.UTC(), "to": to.UTC()})
	if err != nil {
		return nil, err
	}
	rows, err := db.TelemetryDB.QueryContext(ctx, query, args...)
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
	if err := shared.ValidSeriesStep(sel.StepSeconds); err != nil {
		return nil, err
	}
	params := lit.P{"project_id": projectId, "from": sel.From.UTC(), "to": sel.To.UTC()}
	names := make([]string, len(sel.Names))
	for i, name := range sel.Names {
		key := fmt.Sprintf("name_%d", i)
		names[i] = ":" + key
		params[key] = name
	}
	where := " WHERE project_id = :project_id AND name IN (" + strings.Join(names, ", ") + ") AND recorded_at >= :from AND recorded_at <= :to"
	for i, f := range sel.Filters {
		fk, fv := fmt.Sprintf("fk_%d", i), fmt.Sprintf("fv_%d", i)
		if f.KeyIsExact() {
			where += fmt.Sprintf(" AND EXISTS (SELECT 1 FROM json_each(metric_points.tags) AS j WHERE j.key = :%s AND json_extract_string(j.value, '$') = :%s)", fk, fv)
			params[fk] = f.Key
		} else {
			where += fmt.Sprintf(" AND EXISTS (SELECT 1 FROM json_each(metric_points.tags) AS j WHERE j.key LIKE :%s ESCAPE '\\' AND json_extract_string(j.value, '$') = :%s)", fk, fv)
			params[fk] = f.KeyLikePattern()
		}
		params[fv] = f.Value
	}

	var query string
	switch {
	case sel.SeriesOnly:
		query = "SELECT name, tags, CAST(0 AS BIGINT), 0.0, 0.0, 0.0 FROM metric_points" + where + " GROUP BY name, tags"
	case sel.StepSeconds == shared.SeriesStepRaw:
		query = "SELECT name, tags, epoch_ms(recorded_at), value, value, value FROM metric_points" + where
	default:
		query = "SELECT name, tags, CAST(epoch(" + timeBucketExpr("recorded_at", sel.StepSeconds) + ") AS BIGINT) * 1000 AS bucket, avg(value), min(value), max(value) FROM metric_points" + where +
			" GROUP BY name, tags, bucket"
	}
	if sel.MaxSamples > 0 {
		query += fmt.Sprintf(" LIMIT %d", sel.MaxSamples+1)
	}

	parsed, args, err := lit.ParseNamedQuery(db.Driver, query, params)
	if err != nil {
		return nil, err
	}
	rows, err := db.TelemetryDB.QueryContext(ctx, parsed, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	maxSamples := sel.MaxSamples
	if sel.SeriesOnly {
		// The LIMIT already bounds the series; one past MaxSamples tells the caller
		// to cut the answer short.
		maxSamples = 0
	}
	collector := shared.NewSeriesCollector(maxSamples)
	for rows.Next() {
		var name string
		var tagsJSON *string
		var t int64
		var avg, min, max float64
		if err := rows.Scan(&name, &tagsJSON, &t, &avg, &min, &max); err != nil {
			return nil, err
		}
		raw := ""
		if tagsJSON != nil {
			raw = *tagsJSON
		}
		err := collector.Add(name, raw, func() (map[string]string, error) {
			return shared.DecodeSeriesTags(raw)
		}, t, sel.SeriesValue(name, avg, min, max))
		if err != nil {
			return nil, err
		}
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	return collector.Result(), nil
}
