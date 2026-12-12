//go:build telemetry_ch

package clickhouse

import (
	"context"
	"strconv"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/chdb"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
)

// StreamLogQL hands the log records a LogQL query reads to fn one at a time.
func (r *logRecordRepository) StreamLogQL(ctx context.Context, sel shared.LogQLSelect, fn func(*models.LogRecord) error) error {
	where, args := logqlWhere(sel.LogQLFilter)
	rows, err := chdb.Conn.Query(ctx, sel.SQL(where), args...)
	if err != nil {
		return err
	}
	defer rows.Close()
	for rows.Next() {
		var lr models.LogRecord
		if err := rows.Scan(&lr.Timestamp, &lr.TraceId, &lr.SpanId, &lr.SeverityText, &lr.SeverityNumber, &lr.ServiceName, &lr.Body,
			&lr.ResourceAttributes, &lr.ScopeName, &lr.ScopeAttributes, &lr.LogAttributes); err != nil {
			return err
		}
		if err := fn(&lr); err != nil {
			return err
		}
	}
	return rows.Err()
}

// CountLogQL counts the lines a LogQL query reads, and their bytes, per bucket and
// group.
func (r *logRecordRepository) CountLogQL(ctx context.Context, q shared.LogQLCount) ([]shared.LogQLCountRow, error) {
	where, args := logqlWhere(q.LogQLFilter)
	groups := q.Groups(func(f shared.LogQLField) string { return "toString(" + logqlFieldExpr(f) + ")" })
	query := `SELECT intDiv(toUnixTimestamp64Nano(timestamp) - ? + ? - 1, ?) AS bucket` + groups + `,
		toInt64(count()), toInt64(sum(length(body)))
	FROM log_records WHERE ` + where + `
	GROUP BY bucket` + groups
	if q.Limit > 0 {
		query += " LIMIT " + strconv.Itoa(q.Limit)
	}
	args = append([]any{q.Origin.UnixNano(), q.BucketNs, q.BucketNs}, args...)
	rows, err := chdb.Conn.Query(ctx, query, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	return q.ReadRows(rows)
}

func logqlWhere(f shared.LogQLFilter) (string, []any) {
	// timestamp_date prunes the daily partitions; see buildWhere.
	clauses := []string{"project_id = ?", "timestamp > fromUnixTimestamp64Nano(?)", "timestamp <= fromUnixTimestamp64Nano(?)", "timestamp_date >= ?", "timestamp_date <= ?"}
	args := []any{f.ProjectId, f.After.UnixNano(), f.Until.UnixNano(),
		f.After.UTC().AddDate(0, 0, -1).Format(time.DateOnly),
		f.Until.UTC().AddDate(0, 0, 1).Format(time.DateOnly)}
	return f.LogQLWhere(clauses, args, logqlFieldExpr, "position(body, ?)")
}

// logqlFieldExpr reads a field. An attribute's key is alphanumeric, so it is
// written into the query as it is. A missing map key reads as an empty string.
func logqlFieldExpr(f shared.LogQLField) string {
	switch f.Kind {
	case shared.LogQLService:
		return "service_name"
	case shared.LogQLLevel:
		return "toUInt8(" + shared.LogLevelSQL + ")"
	}
	key := "'" + f.Key + "'"
	return "multiIf(resource_attributes[" + key + "] != '', resource_attributes[" + key + "], log_attributes[" + key + "] != '', log_attributes[" + key + "], scope_attributes[" + key + "])"
}
