//go:build telemetry_ch

package clickhouse

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"strings"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/chdb"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"

	"github.com/ClickHouse/clickhouse-go/v2/lib/driver"
	"github.com/google/uuid"
)

type endpointRepository struct{}

func (e *endpointRepository) InsertAsync(ctx context.Context, lines []models.Endpoint) error {
	if len(lines) == 0 {
		return nil
	}
	return chdb.SendBatch(ctx, "INSERT INTO endpoints_v2 (id, project_id, endpoint, duration, recorded_at, status_code, body_size, client_ip, attributes, app_version, server_name, trace_id, span_id, parent_span_id, is_stream, is_root)", endpointsPartition, func(batch driver.Batch) error {
		for _, t := range lines {
			attributesJSON := "{}"
			if len(t.Attributes) != 0 {
				if attributesBytes, err := json.Marshal(t.Attributes); err == nil {
					attributesJSON = string(attributesBytes)
				}
			}
			isStream := uint8(0)
			if t.IsStream {
				isStream = 1
			}
			isRoot := uint8(0)
			if t.IsRoot {
				isRoot = 1
			}
			if err := batch.Append(t.Id, t.ProjectId, t.Endpoint, int64(t.Duration), t.RecordedAt, t.StatusCode, t.BodySize, t.ClientIP, attributesJSON, t.AppVersion, t.ServerName, t.TraceId, t.SpanId, t.ParentSpanId, isStream, isRoot); err != nil {
				return err
			}
		}
		return nil
	})
}

func (e *endpointRepository) CountBetween(ctx context.Context, projectId uuid.UUID, start, end time.Time) (int64, error) {
	var count uint64
	err := chdb.Conn.QueryRow(ctx, "SELECT count() FROM endpoints_v2 WHERE project_id = ? AND recorded_at >= ? AND recorded_at <= ?", projectId, start, end).Scan(&count)
	return int64(count), err
}

// The LIMIT stops the read at the first matching row, where a count reads every
// row of the project in the window.
func (e *endpointRepository) ExistsBetween(ctx context.Context, projectId uuid.UUID, start, end time.Time) (bool, error) {
	var found uint64
	err := chdb.Conn.QueryRow(ctx, "SELECT count() FROM (SELECT 1 FROM endpoints_v2 WHERE project_id = ? AND recorded_at >= ? AND recorded_at <= ? LIMIT 1)", projectId, start, end).Scan(&found)
	return found > 0, err
}

func (e *endpointRepository) FindAll(ctx context.Context, projectId uuid.UUID, fromDate, toDate time.Time, page, pageSize int, orderBy string) ([]models.Endpoint, int64, error) {
	var count uint64
	err := chdb.Conn.QueryRow(ctx, "SELECT count() FROM endpoints_v2 WHERE project_id = ? AND recorded_at >= ? AND recorded_at <= ?", projectId, fromDate, toDate).Scan(&count)
	if err != nil {
		return nil, 0, err
	}

	offset := (page - 1) * pageSize

	allowedOrderBy := map[string]bool{
		"recorded_at": true,
		"duration":    true,
		"status_code": true,
		"body_size":   true,
	}

	if !allowedOrderBy[orderBy] {
		orderBy = "recorded_at"
	}

	query := "SELECT id, project_id, endpoint, duration, recorded_at, status_code, body_size, client_ip, attributes, app_version, server_name, trace_id, span_id, parent_span_id FROM endpoints_v2 WHERE project_id = ? AND recorded_at >= ? AND recorded_at <= ? ORDER BY " + orderBy + " DESC LIMIT ? OFFSET ?"
	rows, err := chdb.Conn.Query(ctx, query, projectId, fromDate, toDate, pageSize, offset)
	if err != nil {
		return nil, 0, err
	}
	defer rows.Close()

	var endpoints []models.Endpoint
	for rows.Next() {
		var t models.Endpoint
		var attributesJSON string
		if err := rows.Scan(&t.Id, &t.ProjectId, &t.Endpoint, &t.Duration, &t.RecordedAt, &t.StatusCode, &t.BodySize, &t.ClientIP, &attributesJSON, &t.AppVersion, &t.ServerName, &t.TraceId, &t.SpanId, &t.ParentSpanId); err != nil {
			return nil, 0, err
		}
		if attributesJSON != "" && attributesJSON != "{}" {
			if err := json.Unmarshal([]byte(attributesJSON), &t.Attributes); err != nil {
				t.Attributes = nil
			}
		}
		endpoints = append(endpoints, t)
	}

	return endpoints, int64(count), nil
}

func endpointFilterClause(col, search, rootFilter, methodFilter string) (string, []interface{}) {
	clause := ""
	var args []interface{}
	if search != "" {
		clause += " AND positionCaseInsensitiveUTF8(" + col + "endpoint, ?) > 0"
		args = append(args, search)
	}
	switch rootFilter {
	case "root":
		clause += " AND " + col + "is_root = 1"
	case "non_root":
		clause += " AND " + col + "is_root = 0"
	}
	if methodFilter != "" {
		// upper(), not upperUTF8(): method tokens are ASCII, matching the embedded backends' ASCII-only UPPER().
		clause += " AND startsWith(upper(" + col + "endpoint), ?)"
		args = append(args, shared.MethodPrefix(methodFilter))
	}
	return clause, args
}

func (e *endpointRepository) FindGroupedByEndpoint(ctx context.Context, projectId uuid.UUID, fromDate, toDate time.Time, page, pageSize int, orderBy string, sortDirection string, search string, rootFilter string, methodFilter string) ([]models.EndpointStats, int64, error) {
	// Count query uses bare column names; main query uses e. prefix for LEFT JOIN
	filterClause, filterArgs := endpointFilterClause("", search, rootFilter, methodFilter)
	joinFilterClause, _ := endpointFilterClause("e.", search, rootFilter, methodFilter)
	whereClause := "project_id = ? AND recorded_at >= ? AND recorded_at <= ?" + filterClause
	joinWhereClause := "e.project_id = ? AND e.recorded_at >= ? AND e.recorded_at <= ?" + joinFilterClause
	args := append([]interface{}{projectId, fromDate, toDate}, filterArgs...)

	// Count unique endpoints
	var count uint64
	countQuery := "SELECT uniq(endpoint) FROM endpoints_v2 WHERE " + whereClause
	err := chdb.Conn.QueryRow(ctx, countQuery, args...).Scan(&count)
	if err != nil {
		return nil, 0, err
	}

	offset := (page - 1) * pageSize

	// Map frontend field names to SQL expressions
	orderByMap := map[string]string{
		"count":        "count",
		"p50_duration": "p50_duration",
		"p95_duration": "p95_duration",
		"p99_duration": "p99_duration",
		"avg_duration": "avg_duration",
		"last_seen":    "last_seen",
		"impact":       "impact",
	}

	orderExpr, ok := orderByMap[orderBy]
	if !ok {
		orderExpr = "impact" // Default to impact
	}

	// Validate sort direction
	sortDir := "DESC"
	if sortDirection == "asc" {
		sortDir = "ASC"
	}

	query := `SELECT
		endpoint, total_count as count, p50_duration, p95_duration, p99_duration,
		avg_duration, last_seen, offset_ms,
		satisfied_count, tolerating_count, bad_count, client_error_count,
		server_error_count, is_stream, has_root, has_non_root,
		if(is_stream = 1,
			-- Streaming endpoints: skip Apdex + P99 (duration-driven, meaningless
			-- for connection lifetimes). Substitute server_error_count for
			-- bad_count so a 30s SSE connection isn't classified as "bad" by
			-- duration. Keeps components 2, 4, 5 of the normal impact formula.
			greatest(
				multiIf(
					server_error_count / total_count > 0.33, 0.75,
					server_error_count / total_count > 0.20, 0.50,
					server_error_count / total_count > 0.10, 0.25, 0.0),
				if(endpoint != 'UNMATCHED' AND total_count > 10,
					multiIf(
						client_error_count / total_count > 0.50, 0.75,
						client_error_count / total_count > 0.25, 0.50, 0.0),
					0.0),
				multiIf(
					server_error_count / total_count > 0.10 AND server_error_count >= 500, 0.75,
					server_error_count / total_count > 0.10 AND server_error_count >= 50, 0.50,
					server_error_count / total_count > 0.05 AND server_error_count >= 2000, 0.75,
					server_error_count / total_count > 0.05 AND server_error_count >= 500, 0.50,
					server_error_count / total_count > 0.05 AND server_error_count >= 50, 0.25,
					server_error_count / total_count > 0.01 AND server_error_count >= 10000, 0.75,
					server_error_count / total_count > 0.01 AND server_error_count >= 2000, 0.50,
					server_error_count / total_count > 0.01 AND server_error_count >= 500, 0.25,
					0.0)
			),
			greatest(
			if(total_count > 0,
				1.0 - ((satisfied_count + tolerating_count * 0.5) / total_count), 0.0),
			multiIf(
				bad_count / total_count > 0.33, 0.75,
				bad_count / total_count > 0.20, 0.50,
				bad_count / total_count > 0.10, 0.25, 0.0),
			multiIf(
				toFloat64(p99_duration) - toFloat64(offset_ms) * 1000000 > 8000000000, 0.75,
				toFloat64(p99_duration) - toFloat64(offset_ms) * 1000000 > 6000000000, 0.50,
				toFloat64(p99_duration) - toFloat64(offset_ms) * 1000000 > 3000000000, 0.25, 0.0),
			if(endpoint != 'UNMATCHED' AND total_count > 10,
				multiIf(
					client_error_count / total_count > 0.50, 0.75,
					client_error_count / total_count > 0.25, 0.50, 0.0),
				0.0),
			multiIf(
				bad_count / total_count > 0.10 AND bad_count >= 500, 0.75,
				bad_count / total_count > 0.10 AND bad_count >= 50, 0.50,
				bad_count / total_count > 0.05 AND bad_count >= 2000, 0.75,
				bad_count / total_count > 0.05 AND bad_count >= 500, 0.50,
				bad_count / total_count > 0.05 AND bad_count >= 50, 0.25,
				bad_count / total_count > 0.01 AND bad_count >= 10000, 0.75,
				bad_count / total_count > 0.01 AND bad_count >= 2000, 0.50,
				bad_count / total_count > 0.01 AND bad_count >= 500, 0.25,
				0.0)
		)) as impact
	FROM (
		SELECT
			endpoint,
			offset_ms,
			is_stream,
			count() as total_count,
			quantile(0.5)(duration) as p50_duration,
			quantile(0.95)(duration) as p95_duration,
			quantile(0.99)(duration) as p99_duration,
			avg(duration) as avg_duration,
			max(recorded_at) as last_seen,
			countIf(duration <= (750000000 + toInt64(offset_ms) * 1000000)
				AND status_code < 500) as satisfied_count,
			countIf(duration > (750000000 + toInt64(offset_ms) * 1000000)
				AND duration <= (1500000000 + toInt64(offset_ms) * 1000000)
				AND status_code < 500) as tolerating_count,
			countIf(duration > (1500000000 + toInt64(offset_ms) * 1000000)
				OR status_code >= 500) as bad_count,
			countIf(status_code >= 400 AND status_code < 500) as client_error_count,
			countIf(status_code >= 500) as server_error_count,
			max(is_root) as has_root,
			max(if(is_root = 0, 1, 0)) as has_non_root
		FROM (
			SELECT e.endpoint, e.duration, e.status_code, e.recorded_at, e.is_stream, e.is_root,
				   s.offset_ms as offset_ms
			FROM endpoints_v2 e
			LEFT JOIN (SELECT * FROM slow_endpoints FINAL) AS s
				ON e.endpoint = s.endpoint AND e.project_id = s.project_id
			WHERE ` + joinWhereClause + `
		)
		GROUP BY endpoint, offset_ms, is_stream
	)
	ORDER BY ` + orderExpr + ` ` + sortDir + `
	LIMIT ? OFFSET ?`

	// Add pagination args
	queryArgs := append(args, pageSize, offset)

	rows, err := chdb.Conn.Query(ctx, query, queryArgs...)
	if err != nil {
		return nil, 0, err
	}
	defer rows.Close()

	var stats []models.EndpointStats
	for rows.Next() {
		var s models.EndpointStats
		var p50, p95, p99, avg float64
		var offsetMs uint32
		var satisfiedCount, toleratingCount, badCount, clientErrorCount, serverErrorCount uint64
		var isStream, hasRoot, hasNonRoot uint8
		if err := rows.Scan(&s.Endpoint, &s.Count, &p50, &p95, &p99, &avg, &s.LastSeen,
			&offsetMs, &satisfiedCount, &toleratingCount, &badCount, &clientErrorCount,
			&serverErrorCount, &isStream, &hasRoot, &hasNonRoot, &s.Impact); err != nil {
			return nil, 0, err
		}
		s.IsStream = isStream == 1
		s.HasRoot = hasRoot == 1
		s.HasNonRoot = hasNonRoot == 1
		if s.IsStream {
			// Latency/Apdex are zero for streams. Impact came from the
			// stream-specific branch of the SQL (status-code components only);
			// the reason is computed from the same status-code aggregates.
			s.ImpactReason = shared.ComputeStreamImpactReason(s.Endpoint, s.Count, serverErrorCount, clientErrorCount)
			stats = append(stats, s)
			continue
		}
		s.P50Duration = time.Duration(p50)
		s.P95Duration = time.Duration(p95)
		s.P99Duration = time.Duration(p99)
		s.AvgDuration = time.Duration(avg)
		s.ImpactReason = shared.ComputeImpactReason(s.Endpoint, s.Count, satisfiedCount, toleratingCount, badCount, clientErrorCount, p99, offsetMs)
		stats = append(stats, s)
	}

	return stats, int64(count), nil
}

func (e *endpointRepository) FindByEndpoint(ctx context.Context, projectId uuid.UUID, endpoint string, fromDate, toDate time.Time, page, pageSize int, orderBy string, sortDirection string, search string, attributeFilters []shared.SessionAttributeFilter) ([]models.Endpoint, int64, error) {
	whereExtra, extraArgs := buildEndpointFilterClause(search, attributeFilters)
	whereArgs := append([]interface{}{projectId, endpoint, fromDate, toDate}, extraArgs...)

	var count uint64
	err := chdb.Conn.QueryRow(ctx, "SELECT count() FROM endpoints_v2 WHERE project_id = ? AND endpoint = ? AND recorded_at >= ? AND recorded_at <= ?"+whereExtra, whereArgs...).Scan(&count)
	if err != nil {
		return nil, 0, err
	}

	offset := (page - 1) * pageSize

	allowedOrderBy := map[string]bool{
		"recorded_at": true,
		"duration":    true,
		"status_code": true,
		"body_size":   true,
	}

	if !allowedOrderBy[orderBy] {
		orderBy = "recorded_at"
	}

	// Validate sort direction
	sortDir := "DESC"
	if sortDirection == "asc" {
		sortDir = "ASC"
	}

	query := "SELECT id, project_id, endpoint, duration, recorded_at, status_code, body_size, client_ip, attributes, app_version, server_name, trace_id, span_id, parent_span_id FROM endpoints_v2 WHERE project_id = ? AND endpoint = ? AND recorded_at >= ? AND recorded_at <= ?" + whereExtra + " ORDER BY " + orderBy + " " + sortDir + " LIMIT ? OFFSET ?"
	rows, err := chdb.Conn.Query(ctx, query, append(whereArgs, pageSize, offset)...)
	if err != nil {
		return nil, 0, err
	}
	defer rows.Close()

	var endpoints []models.Endpoint
	for rows.Next() {
		var t models.Endpoint
		var attributesJSON string
		if err := rows.Scan(&t.Id, &t.ProjectId, &t.Endpoint, &t.Duration, &t.RecordedAt, &t.StatusCode, &t.BodySize, &t.ClientIP, &attributesJSON, &t.AppVersion, &t.ServerName, &t.TraceId, &t.SpanId, &t.ParentSpanId); err != nil {
			return nil, 0, err
		}
		if attributesJSON != "" && attributesJSON != "{}" {
			if err := json.Unmarshal([]byte(attributesJSON), &t.Attributes); err != nil {
				t.Attributes = nil
			}
		}
		endpoints = append(endpoints, t)
	}

	return endpoints, int64(count), nil
}

func buildEndpointFilterClause(search string, filters []shared.SessionAttributeFilter) (string, []interface{}) {
	// attributes is a JSON string on endpoints_v2, read as a map so it filters like session attributes.
	const attributes = "JSONExtract(attributes, 'Map(String, String)')"
	var sb strings.Builder
	args := []interface{}{}
	if s := strings.TrimSpace(search); s != "" {
		sb.WriteString(" AND arrayExists(v -> positionCaseInsensitiveUTF8(v, ?) > 0, mapValues(" + attributes + "))")
		args = append(args, s)
	}
	for _, f := range filters {
		if f.Key == "" {
			continue
		}
		sb.WriteString(" AND ")
		if f.Exclude {
			sb.WriteString("NOT ")
		}
		sb.WriteString("(mapContains(" + attributes + ", ?) AND ")
		if f.Contains {
			sb.WriteString("positionCaseInsensitiveUTF8(" + attributes + "[?], ?) > 0)")
		} else {
			sb.WriteString(attributes + "[?] = ?)")
		}
		args = append(args, f.Key, f.Key, f.Value)
	}
	return sb.String(), args
}

// FindById returns a single endpoint by ID
func (e *endpointRepository) FindById(ctx context.Context, projectId, endpointId uuid.UUID, recordedAt *time.Time) (*models.Endpoint, error) {
	query := `SELECT id, project_id, endpoint, duration, recorded_at, status_code, body_size, client_ip, attributes, app_version, server_name, trace_id, span_id, parent_span_id, is_root
		FROM endpoints_v2
		WHERE project_id = ? AND id = ?`
	args := []any{projectId, endpointId}
	if recordedAt != nil {
		from, to := shared.TraceWindowBounds(*recordedAt)
		query += ` AND recorded_at >= ? AND recorded_at <= ?`
		args = append(args, from, to)
	}
	query += ` LIMIT 1`

	var t models.Endpoint
	var attributesJSON string
	var isRoot uint8

	err := chdb.Conn.QueryRow(ctx, query, args...).Scan(
		&t.Id, &t.ProjectId, &t.Endpoint, &t.Duration, &t.RecordedAt,
		&t.StatusCode, &t.BodySize, &t.ClientIP, &attributesJSON, &t.AppVersion, &t.ServerName, &t.TraceId, &t.SpanId, &t.ParentSpanId, &isRoot)
	t.IsRoot = isRoot == 1

	if err != nil {
		if errors.Is(err, sql.ErrNoRows) {
			return nil, nil
		}
		return nil, err
	}

	if attributesJSON != "" && attributesJSON != "{}" {
		if err := json.Unmarshal([]byte(attributesJSON), &t.Attributes); err != nil {
			t.Attributes = nil
		}
	}

	return &t, nil
}

// CountByHour returns endpoint counts grouped by hour
func (e *endpointRepository) CountByHour(ctx context.Context, projectId uuid.UUID, start, end time.Time) ([]models.TimeSeriesPoint, error) {
	query := `SELECT
		toStartOfHour(recorded_at) as hour,
		toFloat64(count()) as count
	FROM endpoints_v2
	WHERE project_id = ? AND recorded_at >= ? AND recorded_at <= ?
	GROUP BY hour
	ORDER BY hour ASC`

	rows, err := chdb.Conn.Query(ctx, query, projectId, start, end)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	var points []models.TimeSeriesPoint
	for rows.Next() {
		var p models.TimeSeriesPoint
		if err := rows.Scan(&p.Timestamp, &p.Value); err != nil {
			return nil, err
		}
		points = append(points, p)
	}

	return points, nil
}

// AvgDurationByHour returns average response time in ms grouped by hour
func (e *endpointRepository) AvgDurationByHour(ctx context.Context, projectId uuid.UUID, start, end time.Time) ([]models.TimeSeriesPoint, error) {
	query := `SELECT
		toStartOfHour(recorded_at) as hour,
		avg(duration) / 1000000 as avg_duration_ms
	FROM endpoints_v2
	WHERE project_id = ? AND recorded_at >= ? AND recorded_at <= ? AND is_stream = 0
	GROUP BY hour
	ORDER BY hour ASC`

	rows, err := chdb.Conn.Query(ctx, query, projectId, start, end)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	var points []models.TimeSeriesPoint
	for rows.Next() {
		var p models.TimeSeriesPoint
		if err := rows.Scan(&p.Timestamp, &p.Value); err != nil {
			return nil, err
		}
		points = append(points, p)
	}

	return points, nil
}

// ErrorRateByHour returns error rate (percentage) grouped by hour
func (e *endpointRepository) ErrorRateByHour(ctx context.Context, projectId uuid.UUID, start, end time.Time) ([]models.TimeSeriesPoint, error) {
	query := `SELECT
		toStartOfHour(recorded_at) as hour,
		countIf(status_code >= 500) * 100.0 / count() as error_rate
	FROM endpoints_v2
	WHERE project_id = ? AND recorded_at >= ? AND recorded_at <= ?
	GROUP BY hour
	ORDER BY hour ASC`

	rows, err := chdb.Conn.Query(ctx, query, projectId, start, end)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	var points []models.TimeSeriesPoint
	for rows.Next() {
		var p models.TimeSeriesPoint
		if err := rows.Scan(&p.Timestamp, &p.Value); err != nil {
			return nil, err
		}
		points = append(points, p)
	}

	return points, nil
}

// CountByInterval returns endpoint counts grouped by configurable interval in minutes
func (e *endpointRepository) CountByInterval(ctx context.Context, projectId uuid.UUID, start, end time.Time, intervalMinutes int) ([]models.TimeSeriesPoint, error) {
	query := `SELECT
		toStartOfInterval(recorded_at, INTERVAL ? MINUTE) as bucket,
		toFloat64(count()) as count
	FROM endpoints_v2
	WHERE project_id = ? AND recorded_at >= ? AND recorded_at <= ?
	GROUP BY bucket
	ORDER BY bucket ASC`

	rows, err := chdb.Conn.Query(ctx, query, intervalMinutes, projectId, start, end)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	var points []models.TimeSeriesPoint
	for rows.Next() {
		var p models.TimeSeriesPoint
		if err := rows.Scan(&p.Timestamp, &p.Value); err != nil {
			return nil, err
		}
		points = append(points, p)
	}

	return points, nil
}

// AvgDurationByInterval returns average response time in ms grouped by configurable interval
func (e *endpointRepository) AvgDurationByInterval(ctx context.Context, projectId uuid.UUID, start, end time.Time, intervalMinutes int) ([]models.TimeSeriesPoint, error) {
	query := `SELECT
		toStartOfInterval(recorded_at, INTERVAL ? MINUTE) as bucket,
		avg(duration) / 1000000 as avg_duration_ms
	FROM endpoints_v2
	WHERE project_id = ? AND recorded_at >= ? AND recorded_at <= ? AND is_stream = 0
	GROUP BY bucket
	ORDER BY bucket ASC`

	rows, err := chdb.Conn.Query(ctx, query, intervalMinutes, projectId, start, end)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	var points []models.TimeSeriesPoint
	for rows.Next() {
		var p models.TimeSeriesPoint
		if err := rows.Scan(&p.Timestamp, &p.Value); err != nil {
			return nil, err
		}
		points = append(points, p)
	}

	return points, nil
}

// ErrorRateByInterval returns error rate (percentage) grouped by configurable interval
func (e *endpointRepository) ErrorRateByInterval(ctx context.Context, projectId uuid.UUID, start, end time.Time, intervalMinutes int) ([]models.TimeSeriesPoint, error) {
	query := `SELECT
		toStartOfInterval(recorded_at, INTERVAL ? MINUTE) as bucket,
		countIf(status_code >= 500) * 100.0 / count() as error_rate
	FROM endpoints_v2
	WHERE project_id = ? AND recorded_at >= ? AND recorded_at <= ?
	GROUP BY bucket
	ORDER BY bucket ASC`

	rows, err := chdb.Conn.Query(ctx, query, intervalMinutes, projectId, start, end)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	var points []models.TimeSeriesPoint
	for rows.Next() {
		var p models.TimeSeriesPoint
		if err := rows.Scan(&p.Timestamp, &p.Value); err != nil {
			return nil, err
		}
		points = append(points, p)
	}

	return points, nil
}

func (e *endpointRepository) FindWorstEndpoints(ctx context.Context, projectId uuid.UUID, start, end time.Time, limit int) ([]models.EndpointStats, error) {
	query := `SELECT
		endpoint, total_count, p50_duration, p95_duration, p99_duration,
		avg_duration, last_seen, offset_ms,
		satisfied_count, tolerating_count, bad_count, client_error_count,
		greatest(
			if(total_count > 0,
				1.0 - ((satisfied_count + tolerating_count * 0.5) / total_count), 0.0),
			multiIf(
				bad_count / total_count > 0.33, 0.75,
				bad_count / total_count > 0.20, 0.50,
				bad_count / total_count > 0.10, 0.25, 0.0),
			multiIf(
				toFloat64(p99_duration) - toFloat64(offset_ms) * 1000000 > 8000000000, 0.75,
				toFloat64(p99_duration) - toFloat64(offset_ms) * 1000000 > 6000000000, 0.50,
				toFloat64(p99_duration) - toFloat64(offset_ms) * 1000000 > 3000000000, 0.25, 0.0),
			if(endpoint != 'UNMATCHED' AND total_count > 10,
				multiIf(
					client_error_count / total_count > 0.50, 0.75,
					client_error_count / total_count > 0.25, 0.50, 0.0),
				0.0),
			multiIf(
				bad_count / total_count > 0.10 AND bad_count >= 500, 0.75,
				bad_count / total_count > 0.10 AND bad_count >= 50, 0.50,
				bad_count / total_count > 0.05 AND bad_count >= 2000, 0.75,
				bad_count / total_count > 0.05 AND bad_count >= 500, 0.50,
				bad_count / total_count > 0.05 AND bad_count >= 50, 0.25,
				bad_count / total_count > 0.01 AND bad_count >= 10000, 0.75,
				bad_count / total_count > 0.01 AND bad_count >= 2000, 0.50,
				bad_count / total_count > 0.01 AND bad_count >= 500, 0.25,
				0.0)
		) as impact
	FROM (
		SELECT
			endpoint,
			offset_ms,
			count() as total_count,
			quantile(0.5)(duration) as p50_duration,
			quantile(0.95)(duration) as p95_duration,
			quantile(0.99)(duration) as p99_duration,
			avg(duration) as avg_duration,
			max(recorded_at) as last_seen,
			countIf(duration <= (750000000 + toInt64(offset_ms) * 1000000)
				AND status_code < 500) as satisfied_count,
			countIf(duration > (750000000 + toInt64(offset_ms) * 1000000)
				AND duration <= (1500000000 + toInt64(offset_ms) * 1000000)
				AND status_code < 500) as tolerating_count,
			countIf(duration > (1500000000 + toInt64(offset_ms) * 1000000)
				OR status_code >= 500) as bad_count,
			countIf(status_code >= 400 AND status_code < 500) as client_error_count
		FROM (
			SELECT e.endpoint, e.duration, e.status_code, e.recorded_at,
				   s.offset_ms as offset_ms
			FROM endpoints_v2 e
			LEFT JOIN (SELECT * FROM slow_endpoints FINAL) AS s
				ON e.endpoint = s.endpoint AND e.project_id = s.project_id
			WHERE e.project_id = ? AND e.recorded_at >= ? AND e.recorded_at <= ? AND e.is_stream = 0
		)
		GROUP BY endpoint, offset_ms
	)
	ORDER BY impact DESC
	LIMIT ?`

	rows, err := chdb.Conn.Query(ctx, query, projectId, start, end, limit)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	var stats []models.EndpointStats
	for rows.Next() {
		var s models.EndpointStats
		var p50, p95, p99, avg float64
		var offsetMs uint32
		var satisfiedCount, toleratingCount, badCount, clientErrorCount uint64
		if err := rows.Scan(&s.Endpoint, &s.Count, &p50, &p95, &p99, &avg, &s.LastSeen,
			&offsetMs, &satisfiedCount, &toleratingCount, &badCount, &clientErrorCount,
			&s.Impact); err != nil {
			return nil, err
		}
		s.P50Duration = time.Duration(p50)
		s.P95Duration = time.Duration(p95)
		s.P99Duration = time.Duration(p99)
		s.AvgDuration = time.Duration(avg)
		s.ImpactReason = shared.ComputeImpactReason(s.Endpoint, s.Count, satisfiedCount, toleratingCount, badCount, clientErrorCount, p99, offsetMs)
		stats = append(stats, s)
	}

	return stats, nil
}

// GetEndpointStats returns aggregate statistics for a specific endpoint
func (e *endpointRepository) GetEndpointStats(ctx context.Context, projectId uuid.UUID, endpoint string, start, end time.Time) (*models.EndpointDetailStats, error) {
	// Calculate time range duration for throughput calculation
	durationMinutes := end.Sub(start).Minutes()
	if durationMinutes < 1 {
		durationMinutes = 1
	}

	query := `SELECT
		count() as count,
		if(count() > 0, avg(if(is_stream = 0, duration, NULL)) / 1000000, 0) as avg_duration_ms,
		if(count() > 0, quantile(0.5)(if(is_stream = 0, duration, NULL)) / 1000000, 0) as p50_duration_ms,
		if(count() > 0, quantile(0.95)(if(is_stream = 0, duration, NULL)) / 1000000, 0) as p95_duration_ms,
		if(count() > 0, quantile(0.99)(if(is_stream = 0, duration, NULL)) / 1000000, 0) as p99_duration_ms,
		if(count() > 0, countIf(status_code >= 500) * 100.0 / count(), 0) as error_rate,
		if(count() > 0,
			countIf(duration <= 500000000 AND status_code < 500 AND is_stream = 0) +
			(countIf(duration > 500000000 AND duration <= 2000000000 AND status_code < 500 AND is_stream = 0) * 0.5),
			0) as satisfied_tolerating,
		max(is_stream) as has_stream,
		countIf(is_stream = 0) as non_stream_count
	FROM endpoints_v2
	WHERE project_id = ? AND endpoint = ? AND recorded_at >= ? AND recorded_at <= ?`

	var stats models.EndpointDetailStats
	var count uint64
	var satisfiedTolerating float64
	var isStream uint8
	var nonStreamCount uint64

	err := chdb.Conn.QueryRow(ctx, query, projectId, endpoint, start, end).Scan(
		&count,
		&stats.AvgDuration,
		&stats.MedianDuration,
		&stats.P95Duration,
		&stats.P99Duration,
		&stats.ErrorRate,
		&satisfiedTolerating,
		&isStream,
		&nonStreamCount,
	)
	if err != nil {
		return nil, err
	}

	stats.Count = int64(count)
	stats.IsStream = isStream == 1
	// Apdex is the share of non-stream requests in the satisfied/tolerating bucket.
	if !stats.IsStream && nonStreamCount > 0 {
		stats.Apdex = satisfiedTolerating / float64(nonStreamCount)
	}
	// Calculate throughput (requests per minute)
	stats.Throughput = float64(count) / durationMinutes

	if stats.IsStream {
		stats.AvgDuration = 0
		stats.MedianDuration = 0
		stats.P95Duration = 0
		stats.P99Duration = 0
		stats.Apdex = 0
	}

	return &stats, nil
}

// GetEndpointStackedChart returns time-bucketed data for top 5 endpoints by metric + "Other"
func (e *endpointRepository) GetEndpointStackedChart(ctx context.Context, projectId uuid.UUID, start, end time.Time, intervalMinutes int, metricType string, search, rootFilter, methodFilter string) (*models.EndpointStackedChartResponse, error) {
	filterClause, filterArgs := endpointFilterClause("", search, rootFilter, methodFilter)

	var metricExpr string
	switch metricType {
	case "total_time":
		metricExpr = "count() * quantile(0.5)(duration) / 1000000"
	case "p95":
		metricExpr = "quantile(0.95)(duration) / 1000000"
	case "p99":
		metricExpr = "quantile(0.99)(duration) / 1000000"
	default: // p50
		metricExpr = "quantile(0.5)(duration) / 1000000"
	}

	// Step 1: Get top 5 endpoints ranked by selected metric (streams excluded)
	rankQuery := `SELECT endpoint, ` + metricExpr + ` as metric_value
		FROM endpoints_v2
		WHERE project_id = ? AND recorded_at >= ? AND recorded_at <= ? AND is_stream = 0` + filterClause + `
		GROUP BY endpoint
		ORDER BY metric_value DESC
		LIMIT 5`

	rankArgs := append([]interface{}{projectId, start, end}, filterArgs...)
	rows, err := chdb.Conn.Query(ctx, rankQuery, rankArgs...)
	if err != nil {
		return nil, err
	}

	var topEndpoints []string
	for rows.Next() {
		var endpoint string
		var metricValue float64
		if err := rows.Scan(&endpoint, &metricValue); err != nil {
			rows.Close()
			return nil, err
		}
		topEndpoints = append(topEndpoints, endpoint)
	}
	rows.Close()

	if len(topEndpoints) == 0 {
		return &models.EndpointStackedChartResponse{
			Endpoints: []string{},
			Series:    []models.EndpointTimeSeriesPoint{},
		}, nil
	}

	// Step 2: Build the time-bucketed query with top endpoints + "Other"
	caseExpr := "multiIf("
	for range topEndpoints {
		caseExpr += "endpoint = ?, ?, "
	}
	caseExpr += "'Other')"

	timeSeriesQuery := `SELECT
		toStartOfInterval(recorded_at, INTERVAL ? MINUTE) as bucket,
		` + caseExpr + ` as endpoint_category,
		` + metricExpr + ` as metric_value
	FROM endpoints_v2
	WHERE project_id = ? AND recorded_at >= ? AND recorded_at <= ? AND is_stream = 0` + filterClause + `
	GROUP BY bucket, endpoint_category
	ORDER BY bucket ASC, endpoint_category ASC`

	args := make([]interface{}, 0, len(topEndpoints)*2+4+len(filterArgs))
	args = append(args, intervalMinutes)
	for _, ep := range topEndpoints {
		args = append(args, ep, ep)
	}
	args = append(args, projectId, start, end)
	args = append(args, filterArgs...)

	rows, err = chdb.Conn.Query(ctx, timeSeriesQuery, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	var series []models.EndpointTimeSeriesPoint
	for rows.Next() {
		var p models.EndpointTimeSeriesPoint
		if err := rows.Scan(&p.Timestamp, &p.Endpoint, &p.Value); err != nil {
			return nil, err
		}
		series = append(series, p)
	}

	// Build final endpoint list (top 5 + Other if there are other endpoints)
	endpointSet := make(map[string]bool)
	for _, p := range series {
		endpointSet[p.Endpoint] = true
	}

	finalEndpoints := make([]string, 0, len(topEndpoints)+1)
	finalEndpoints = append(finalEndpoints, topEndpoints...)
	if endpointSet["Other"] {
		finalEndpoints = append(finalEndpoints, "Other")
	}

	return &models.EndpointStackedChartResponse{
		Endpoints: finalEndpoints,
		Series:    series,
	}, nil
}

func (e *endpointRepository) GetSlowEndpoint(ctx context.Context, projectId uuid.UUID, endpoint string) (uint32, string, error) {
	var offsetMs uint32
	var reason string
	err := chdb.Conn.QueryRow(ctx, "SELECT offset_ms, reason FROM slow_endpoints FINAL WHERE project_id = ? AND endpoint = ?", projectId, endpoint).Scan(&offsetMs, &reason)
	return offsetMs, reason, err
}

func (e *endpointRepository) UpsertSlowEndpoint(ctx context.Context, projectId uuid.UUID, endpoint string, offsetMs uint32, reason string) error {
	err := chdb.Conn.Exec(ctx, "ALTER TABLE slow_endpoints DELETE WHERE project_id = ? AND endpoint = ?", projectId, endpoint)
	if err != nil {
		return err
	}
	batch, err := chdb.Conn.PrepareBatch(ctx, "INSERT INTO slow_endpoints (project_id, endpoint, offset_ms, reason)")
	if err != nil {
		return err
	}
	if err := batch.Append(projectId, endpoint, offsetMs, reason); err != nil {
		return err
	}
	return batch.Send()
}

func (e *endpointRepository) FindByTraceIds(ctx context.Context, traceIds []string, projectIds []uuid.UUID, recordedAt *time.Time) ([]models.Endpoint, error) {
	if len(projectIds) == 0 || len(traceIds) == 0 {
		return nil, nil
	}
	query := `SELECT id, project_id, endpoint, duration, recorded_at, status_code, body_size, client_ip, attributes, app_version, server_name, trace_id, span_id, parent_span_id, is_root
		FROM endpoints_v2
		WHERE trace_id IN (?) AND project_id IN (?)`
	args := []any{traceIds, projectIds}
	if recordedAt != nil {
		from, to := shared.DistributedTraceWindowBounds(*recordedAt)
		query += ` AND recorded_at >= ? AND recorded_at <= ?`
		args = append(args, from, to)
	}
	query += ` ORDER BY recorded_at ASC`

	rows, err := chdb.Conn.Query(ctx, query, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	var endpoints []models.Endpoint
	for rows.Next() {
		var t models.Endpoint
		var attributesJSON string
		if err := rows.Scan(&t.Id, &t.ProjectId, &t.Endpoint, &t.Duration, &t.RecordedAt,
			&t.StatusCode, &t.BodySize, &t.ClientIP, &attributesJSON, &t.AppVersion, &t.ServerName, &t.TraceId, &t.SpanId, &t.ParentSpanId, &t.IsRoot); err != nil {
			return nil, err
		}
		if attributesJSON != "" && attributesJSON != "{}" {
			if err := json.Unmarshal([]byte(attributesJSON), &t.Attributes); err != nil {
				t.Attributes = nil
			}
		}
		endpoints = append(endpoints, t)
	}
	return endpoints, nil
}

var EndpointRepository = &endpointRepository{}
