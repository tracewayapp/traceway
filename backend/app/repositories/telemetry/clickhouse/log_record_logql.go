//go:build telemetry_ch

package clickhouse

import (
	"context"
	"strconv"
	"strings"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/chdb"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
)

// StreamLogQL hands the log records a LogQL query reads to fn one at a time.
func (r *logRecordRepository) StreamLogQL(ctx context.Context, sel shared.LogQLSelect, fn func(*models.LogRecord) error) error {
	where, args := logqlWhere(sel.LogQLFilter)
	query := `SELECT id, project_id, timestamp, trace_id, span_id, trace_flags,
		severity_text, severity_number, service_name, body,
		resource_schema_url, resource_attributes,
		scope_schema_url, scope_name, scope_version, scope_attributes,
		log_attributes
	FROM log_records WHERE ` + where
	switch sel.Order {
	case shared.LogQLAscending:
		query += " ORDER BY timestamp, id"
	case shared.LogQLDescending:
		query += " ORDER BY timestamp DESC, id DESC"
	}
	if sel.Limit > 0 {
		query += " LIMIT " + strconv.Itoa(sel.Limit)
	}
	rows, err := chdb.Conn.Query(ctx, query, args...)
	if err != nil {
		return err
	}
	defer rows.Close()
	for rows.Next() {
		var lr models.LogRecord
		if err := rows.Scan(&lr.Id, &lr.ProjectId, &lr.Timestamp, &lr.TraceId, &lr.SpanId, &lr.TraceFlags,
			&lr.SeverityText, &lr.SeverityNumber, &lr.ServiceName, &lr.Body,
			&lr.ResourceSchemaUrl, &lr.ResourceAttributes,
			&lr.ScopeSchemaUrl, &lr.ScopeName, &lr.ScopeVersion, &lr.ScopeAttributes,
			&lr.LogAttributes); err != nil {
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
	groups := make([]string, len(q.GroupBy))
	for i, f := range q.GroupBy {
		groups[i] = "toString(" + logqlFieldExpr(f) + ")"
	}
	selectGroups, groupBy := "", ""
	if len(groups) > 0 {
		selectGroups = ", " + strings.Join(groups, ", ")
		groupBy = ", " + strings.Join(groups, ", ")
	}
	query := `SELECT intDiv(toUnixTimestamp64Nano(timestamp) - ? + ? - 1, ?) AS bucket` + selectGroups + `,
		count(), sum(length(body))
	FROM log_records WHERE ` + where + `
	GROUP BY bucket` + groupBy
	args = append([]any{q.Origin.UnixNano(), q.BucketNs, q.BucketNs}, args...)
	rows, err := chdb.Conn.Query(ctx, query, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []shared.LogQLCountRow
	for rows.Next() {
		row := shared.LogQLCountRow{Values: make([]string, len(groups))}
		var count, bytes uint64
		dest := []any{&row.Bucket}
		for i := range row.Values {
			dest = append(dest, &row.Values[i])
		}
		dest = append(dest, &count, &bytes)
		if err := rows.Scan(dest...); err != nil {
			return nil, err
		}
		row.Count, row.Bytes = int64(count), int64(bytes)
		out = append(out, row)
	}
	return out, rows.Err()
}

func logqlWhere(f shared.LogQLFilter) (string, []any) {
	// timestamp_date prunes the daily partitions; see buildWhere.
	clauses := []string{"project_id = ?", "timestamp > ?", "timestamp <= ?", "timestamp_date >= ?", "timestamp_date <= ?"}
	args := []any{f.ProjectId, f.After, f.Until,
		f.After.UTC().AddDate(0, 0, -1).Format(time.DateOnly),
		f.Until.UTC().AddDate(0, 0, 1).Format(time.DateOnly)}
	for _, c := range f.Conditions {
		expr, values := logqlFieldExpr(c.Field), logqlConditionValues(c)
		if len(values) == 0 {
			if !c.Negate {
				clauses = append(clauses, "1 = 0")
			}
			continue
		}
		op := " IN ("
		if c.Negate {
			op = " NOT IN ("
		}
		clauses = append(clauses, expr+op+strings.Repeat("?, ", len(values)-1)+"?)")
		args = append(args, values...)
	}
	for _, s := range f.LineContains {
		clauses = append(clauses, "position(body, ?) > 0")
		args = append(args, s)
	}
	for _, s := range f.LineExcludes {
		clauses = append(clauses, "position(body, ?) = 0")
		args = append(args, s)
	}
	return strings.Join(clauses, " AND "), args
}

func logqlConditionValues(c shared.LogQLCondition) []any {
	var values []any
	switch c.Field.Kind {
	case shared.LogQLService:
		for _, v := range shared.LogQLServiceValues(c.Values) {
			values = append(values, v)
		}
	case shared.LogQLLevel:
		for _, code := range shared.LogQLLevelCodes(c.Values) {
			values = append(values, uint8(code))
		}
	default:
		for _, v := range c.Values {
			values = append(values, v)
		}
	}
	return values
}

// logqlFieldExpr reads a field. An attribute's key is alphanumeric, so it is
// written into the query as it is. A missing map key reads as ”.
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
