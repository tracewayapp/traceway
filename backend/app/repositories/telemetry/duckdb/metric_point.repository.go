//go:build telemetry_duckdb

package duckdb

import (
	"context"
	"database/sql"
	"fmt"
	"strings"
	"time"

	"github.com/duckdb/duckdb-go/v2"
	"github.com/google/uuid"
	"github.com/tracewayapp/lit/v2"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/sqlitetypes"
)

type metricPointRepository struct{}

type avgResult struct {
	Value float64 `lit:"agg_value"`
}

type distinctServerResult struct {
	ServerName string `lit:"sn"`
}

type tagValueRow struct {
	TagValue string `lit:"tag_value"`
}

func init() {
	models.ExtensionModelRegistrations = append(models.ExtensionModelRegistrations, func(driver lit.Driver) {
		lit.RegisterModel[avgResult](driver)
		lit.RegisterModel[distinctServerResult](driver)
		lit.RegisterModel[tagValueRow](driver)
	})
}

func (r *metricPointRepository) InsertAsync(ctx context.Context, points []models.MetricPoint) error {
	if len(points) == 0 {
		return nil
	}

	return withAppender(ctx, "metric_points", func(appender *duckdb.Appender) {

		for _, p := range points {
			tagsJSON, err := attrJSON(p.Tags)
			if err != nil {
				captureDroppedRow("metric_points", err)
				continue
			}
			if err := appender.AppendRow(p.ProjectId.String(), p.Name, p.Value, tagsJSON, p.RecordedAt.UTC(), p.Tags["server_name"]); err != nil {
				captureDroppedRow("metric_points", err)
			}
		}

	})
}

func (r *metricPointRepository) QueryTimeSeries(ctx context.Context, projectId uuid.UUID, name string, from, to time.Time, intervalMinutes int, aggregation string, tagFilters map[string]string, groupBy string, maxGroups int) (map[string][]models.TimeSeriesPoint, error) {
	var groupKeys []string
	if groupBy != "" {
		groupKeys = []string{groupBy}
	}
	return r.queryTimeSeries(ctx, projectId, name, from, to, intervalMinutes, aggregation, tagFilters, groupKeys, maxGroups)
}

// QueryTimeSeriesByTags groups by every tag in groupBy at once. Result keys are
// the tag values in that order joined by shared.GroupKeySeparator.
func (r *metricPointRepository) QueryTimeSeriesByTags(ctx context.Context, projectId uuid.UUID, name string, from, to time.Time, intervalMinutes int, aggregation string, tagFilters map[string]string, groupBy []string, maxGroups int) (map[string][]models.TimeSeriesPoint, error) {
	return r.queryTimeSeries(ctx, projectId, name, from, to, intervalMinutes, aggregation, tagFilters, groupBy, maxGroups)
}

func (r *metricPointRepository) queryTimeSeries(ctx context.Context, projectId uuid.UUID, name string, from, to time.Time, intervalMinutes int, aggregation string, tagFilters map[string]string, groupKeys []string, maxGroups int) (map[string][]models.TimeSeriesPoint, error) {
	secs := intervalMinutes * 60
	aggFunc := duckdbAggregationFunc(aggregation)
	hasGroupBy := len(groupKeys) > 0

	selectClause := "SELECT " + timeBucketExpr("recorded_at", secs) + " AS bucket"
	if hasGroupBy {
		exprs := make([]string, len(groupKeys))
		for i := range groupKeys {
			exprs[i] = fmt.Sprintf("json_extract_string(tags, '$.\"' || :group_by_%d || '\"')", i)
		}
		selectClause += ", " + strings.Join(exprs, " || :group_sep || ") + " AS group_key"
	}
	isRate := aggregation == "rate"
	if isRate {
		selectClause += ", " + aggFunc + " AS agg_value FROM (" + duckdbRateDeltasQuery + ") WHERE recorded_at >= :from AND delta IS NOT NULL"
	} else {
		selectClause += ", " + aggFunc + " AS agg_value FROM metric_points WHERE project_id = :project_id AND name = :name AND recorded_at >= :from AND recorded_at <= :to"
	}

	params := lit.P{
		"project_id": projectId,
		"name":       name,
		"from":       from.UTC(),
		"to":         to.UTC(),
	}
	if isRate {
		params["lookback"] = from.Add(-shared.RateLookback).UTC()
		params["secs"] = float64(secs)
	}
	for i, key := range groupKeys {
		params[fmt.Sprintf("group_by_%d", i)] = key
	}
	if len(groupKeys) > 1 {
		params["group_sep"] = shared.GroupKeySeparator
	}

	filterClauses := ""
	for i, k := range shared.SortedKeys(tagFilters) {
		fk := fmt.Sprintf("fk_%d", i)
		fv := fmt.Sprintf("fv_%d", i)
		filterClauses += fmt.Sprintf(" AND json_extract_string(tags, '$.\"' || :%s || '\"') = :%s", fk, fv)
		params[fk] = k
		params[fv] = tagFilters[k]
	}

	query := selectClause + filterClauses + " GROUP BY bucket"
	if hasGroupBy {
		query += ", group_key ORDER BY group_key ASC, bucket ASC"
		if maxGroups > 0 {
			query += " LIMIT :row_limit"
			params["row_limit"] = shared.TimeSeriesRowLimit(maxGroups)
		}
	} else {
		query += " ORDER BY bucket ASC"
	}

	parsedQuery, args, err := lit.ParseNamedQuery(db.Driver, query, params)
	if err != nil {
		return nil, err
	}

	rows, err := db.TelemetryDB.QueryContext(ctx, parsedQuery, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	result := make(map[string][]models.TimeSeriesPoint)
	for rows.Next() {
		var bucket time.Time
		var value float64
		groupKey := "__all__"

		if hasGroupBy {
			var groupKeyNullable *string
			if err := rows.Scan(&bucket, &groupKeyNullable, &value); err != nil {
				return nil, err
			}
			if groupKeyNullable != nil {
				groupKey = *groupKeyNullable
			}
		} else {
			if err := rows.Scan(&bucket, &value); err != nil {
				return nil, err
			}
		}

		if groupKey == "" {
			groupKey = "(empty)"
		}
		if shared.GroupCapReached(result, groupKey, maxGroups) {
			break
		}
		result[groupKey] = append(result[groupKey], models.TimeSeriesPoint{
			Timestamp: bucket,
			Value:     value,
		})
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	return result, nil
}

func (r *metricPointRepository) DiscoverMetrics(ctx context.Context, projectId uuid.UUID, from, to time.Time) ([]models.DiscoveredMetric, error) {
	query, args, err := lit.ParseNamedQuery(db.Driver,
		`SELECT name, COALESCE(t.k, '') AS tag_key
		FROM metric_points
		LEFT JOIN LATERAL unnest(json_keys(tags)) AS t(k) ON true
		WHERE project_id = :project_id AND recorded_at >= :from AND recorded_at <= :to
		GROUP BY name, t.k
		ORDER BY name ASC, t.k ASC`,
		lit.P{"project_id": projectId, "from": from.UTC(), "to": to.UTC()})
	if err != nil {
		return nil, err
	}

	rows, err := db.TelemetryDB.QueryContext(ctx, query, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	byName := make(map[string]*models.DiscoveredMetric)
	order := make([]string, 0)
	for rows.Next() {
		var name string
		var tagKey sql.NullString
		if err := rows.Scan(&name, &tagKey); err != nil {
			return nil, err
		}
		m, ok := byName[name]
		if !ok {
			m = &models.DiscoveredMetric{Name: name, TagKeys: []string{}}
			byName[name] = m
			order = append(order, name)
		}
		if tagKey.Valid && tagKey.String != "" {
			m.TagKeys = append(m.TagKeys, tagKey.String)
		}
	}

	metrics := make([]models.DiscoveredMetric, 0, len(order))
	for _, n := range order {
		metrics = append(metrics, *byName[n])
	}
	return metrics, nil
}

func (r *metricPointRepository) DiscoverTagValues(ctx context.Context, projectId uuid.UUID, metricName, tagKey string, from, to time.Time) ([]string, error) {
	results, err := lit.SelectNamed[tagValueRow](shared.Traced(ctx, db.TelemetryDB),
		`SELECT DISTINCT json_extract_string(tags, '$."' || :tag_key || '"') AS tag_value
		FROM metric_points
		WHERE project_id = :project_id AND name = :name AND recorded_at >= :from AND recorded_at <= :to
		AND json_extract_string(tags, '$."' || :tag_key || '"') IS NOT NULL
		AND json_extract_string(tags, '$."' || :tag_key || '"') != ''
		ORDER BY tag_value ASC`,
		lit.P{"project_id": projectId, "name": metricName, "tag_key": tagKey, "from": from.UTC(), "to": to.UTC()})
	if err != nil {
		return nil, err
	}

	values := make([]string, 0, len(results))
	for _, r := range results {
		values = append(values, r.TagValue)
	}
	return values, nil
}

func (r *metricPointRepository) GetAverageBetween(ctx context.Context, projectId uuid.UUID, name string, start, end time.Time) (float64, error) {
	result, err := lit.SelectSingleNamed[avgResult](shared.Traced(ctx, db.TelemetryDB),
		"SELECT COALESCE(avg(value), 0) AS agg_value FROM metric_points WHERE project_id = :project_id AND name = :name AND recorded_at >= :from AND recorded_at <= :to",
		lit.P{"project_id": projectId, "name": name, "from": start.UTC(), "to": end.UTC()})
	if err != nil {
		return 0, err
	}
	if result == nil {
		return 0, nil
	}
	return result.Value, nil
}

func (r *metricPointRepository) GetDistinctServers(ctx context.Context, projectId uuid.UUID, start, end time.Time) ([]string, error) {
	results, err := lit.SelectNamed[distinctServerResult](shared.Traced(ctx, db.TelemetryDB),
		`SELECT DISTINCT server_name AS sn
		FROM metric_points
		WHERE project_id = :project_id AND recorded_at >= :from AND recorded_at <= :to
		AND server_name != ''
		ORDER BY sn ASC`,
		lit.P{"project_id": projectId, "from": start.UTC(), "to": end.UTC()})
	if err != nil {
		return nil, err
	}

	servers := make([]string, 0, len(results))
	for _, r := range results {
		servers = append(servers, r.ServerName)
	}
	return servers, nil
}

// AnyServerSince reports whether a server sent one of the named metrics since the given time.
func (r *metricPointRepository) AnyServerSince(ctx context.Context, projectId uuid.UUID, names []string, since time.Time) (bool, error) {
	for _, name := range names {
		query, args, err := lit.ParseNamedQuery(db.Driver,
			`SELECT EXISTS (SELECT 1 FROM metric_points
			WHERE project_id = :project_id AND name = :name AND recorded_at >= :since AND server_name != '')`,
			lit.P{"project_id": projectId, "name": name, "since": since.UTC()})
		if err != nil {
			return false, err
		}
		var found bool
		if err := db.TelemetryDB.QueryRowContext(ctx, query, args...).Scan(&found); err != nil {
			return false, err
		}
		if found {
			return true, nil
		}
	}
	return false, nil
}

func (r *metricPointRepository) LatestPerServer(ctx context.Context, projectId uuid.UUID, name string, since time.Time) ([]models.ServerLatestPoint, error) {
	query, args, err := lit.ParseNamedQuery(db.Driver,
		`SELECT server_name AS sn,
			arg_max(value, recorded_at) AS latest_value,
			max(recorded_at) AS last_reported_at,
			arg_max(tags, recorded_at) AS latest_tags
		FROM metric_points
		WHERE project_id = :project_id AND name = :name AND recorded_at >= :since AND server_name != ''
		GROUP BY sn ORDER BY sn ASC`,
		lit.P{"project_id": projectId, "name": name, "since": since.UTC()})
	if err != nil {
		return nil, err
	}

	rows, err := db.TelemetryDB.QueryContext(ctx, query, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	var points []models.ServerLatestPoint
	for rows.Next() {
		var p models.ServerLatestPoint
		var tags sqlitetypes.SQLiteJSONMap
		if err := rows.Scan(&p.ServerName, &p.Value, &p.LastReportedAt, &tags); err != nil {
			return nil, err
		}
		p.Tags = map[string]string(tags)
		points = append(points, p)
	}
	return points, rows.Err()
}

func (r *metricPointRepository) GetAverageByIntervalPerServer(ctx context.Context, projectId uuid.UUID, name string, start, end time.Time, intervalMinutes int, servers []string) (map[string][]models.TimeSeriesPoint, error) {
	secs := intervalMinutes * 60

	params := lit.P{
		"project_id": projectId,
		"name":       name,
		"from":       start.UTC(),
		"to":         end.UTC(),
	}

	query := fmt.Sprintf(`SELECT
		%s AS bucket,
		server_name AS sn,
		avg(value) AS avg_value
	FROM metric_points
	WHERE project_id = :project_id AND name = :name AND recorded_at >= :from AND recorded_at <= :to`, timeBucketExpr("recorded_at", secs))

	if len(servers) > 0 {
		placeholders := make([]string, len(servers))
		for i, s := range servers {
			key := fmt.Sprintf("srv_%d", i)
			placeholders[i] = ":" + key
			params[key] = s
		}
		query += " AND server_name IN (" + strings.Join(placeholders, ", ") + ")"
	} else {
		query += " AND server_name != ''"
	}

	query += " GROUP BY bucket, sn ORDER BY bucket ASC, sn ASC"

	parsedQuery, args, err := lit.ParseNamedQuery(db.Driver, query, params)
	if err != nil {
		return nil, err
	}

	rows, err := db.TelemetryDB.QueryContext(ctx, parsedQuery, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	result := make(map[string][]models.TimeSeriesPoint)
	for rows.Next() {
		var bucket time.Time
		var serverName string
		var value float64
		if err := rows.Scan(&bucket, &serverName, &value); err != nil {
			return nil, err
		}

		result[serverName] = append(result[serverName], models.TimeSeriesPoint{
			Timestamp: bucket,
			Value:     value,
		})
	}
	return result, nil
}

const duckdbRateDeltasQuery = "SELECT recorded_at, tags, value - lag(value) OVER (PARTITION BY tags ORDER BY recorded_at) AS delta FROM metric_points WHERE project_id = :project_id AND name = :name AND recorded_at >= :lookback AND recorded_at <= :to"

func duckdbAggregationFunc(agg string) string {
	switch agg {
	case "rate":
		return "sum(CASE WHEN delta > 0 THEN delta ELSE 0 END) / :secs"
	case "min":
		return "min(value)"
	case "max":
		return "max(value)"
	case "sum":
		return "sum(value)"
	case "count":
		return "CAST(COUNT(*) AS DOUBLE)"
	case "last":
		return "arg_max(value, recorded_at)"
	default:
		return "avg(value)"
	}
}

var MetricPointRepository = &metricPointRepository{}
