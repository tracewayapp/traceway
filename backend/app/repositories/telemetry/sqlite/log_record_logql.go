//go:build !telemetry_ch && !telemetry_duckdb

package sqlite

import (
	"context"
	"strconv"

	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/sqlitetypes"
)

// timestampNs reads the stored timestamp, always written with nine fractional
// digits, as Unix nanoseconds.
const timestampNs = `(CAST(strftime('%s', substr(timestamp, 1, 19)) AS INTEGER) * 1000000000 + CAST(substr(timestamp, 21, 9) AS INTEGER))`

// StreamLogQL hands the log records a LogQL query reads to fn one at a time.
func (r *logRecordRepository) StreamLogQL(ctx context.Context, sel shared.LogQLSelect, fn func(*models.LogRecord) error) error {
	where, args := logqlWhere(sel.LogQLFilter)
	return sqlitetypes.StreamLogQL(ctx, sel.SQL(where), args, fn)
}

// CountLogQL counts the lines a LogQL query reads, and their bytes, per bucket and
// group.
func (r *logRecordRepository) CountLogQL(ctx context.Context, q shared.LogQLCount) ([]shared.LogQLCountRow, error) {
	where, args := logqlWhere(q.LogQLFilter)
	groups := q.Groups(logqlFieldExpr)
	query := `SELECT (` + timestampNs + ` - ? + ? - 1) / ? AS bucket` + groups + `,
		COUNT(*), SUM(length(CAST(body AS BLOB)))
	FROM log_records WHERE ` + where + `
	GROUP BY bucket` + groups
	if q.Limit > 0 {
		query += " LIMIT " + strconv.Itoa(q.Limit)
	}
	args = append([]any{q.Origin.UnixNano(), q.BucketNs, q.BucketNs}, args...)
	rows, err := db.TelemetryDB.QueryContext(ctx, query, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	return q.ReadRows(rows)
}

func logqlWhere(f shared.LogQLFilter) (string, []any) {
	clauses := []string{"project_id = ?", "timestamp > ?", "timestamp <= ?"}
	args := []any{f.ProjectId, sqlitetypes.NewSQLiteTime(f.After), sqlitetypes.NewSQLiteTime(f.Until)}
	return f.LogQLWhere(clauses, args, logqlFieldExpr, "INSTR(body, ?)")
}

// logqlFieldExpr reads a field. An attribute's key is alphanumeric, so it is
// written into the JSON path as it is.
func logqlFieldExpr(f shared.LogQLField) string {
	switch f.Kind {
	case shared.LogQLService:
		return "service_name"
	case shared.LogQLLevel:
		return "(" + shared.LogLevelSQL + ")"
	}
	path := `'$."` + f.Key + `"'`
	return "COALESCE(NULLIF(json_extract(resource_attributes, " + path + "), ''), NULLIF(json_extract(log_attributes, " + path + "), ''), NULLIF(json_extract(scope_attributes, " + path + "), ''), '')"
}
