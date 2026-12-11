//go:build telemetry_duckdb

package duckdb

import (
	"context"
	"strings"

	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
)

const logqlColumns = `id, project_id, timestamp, trace_id, span_id, trace_flags,
		severity_text, severity_number, service_name, body,
		resource_schema_url, resource_attributes,
		scope_schema_url, scope_name, scope_version, scope_attributes,
		log_attributes`

// StreamLogQL hands the log records a LogQL query reads to fn one at a time.
func (r *logRecordRepository) StreamLogQL(ctx context.Context, sel shared.LogQLSelect, fn func(*models.LogRecord) error) error {
	where, args := logqlWhere(sel.LogQLFilter)
	query := "SELECT " + logqlColumns + " FROM log_records WHERE " + where
	switch sel.Order {
	case shared.LogQLAscending:
		query += " ORDER BY timestamp, id"
	case shared.LogQLDescending:
		query += " ORDER BY timestamp DESC, id DESC"
	}
	if sel.Limit > 0 {
		query += " LIMIT ?"
		args = append(args, sel.Limit)
	}
	rows, err := db.TelemetryDB.QueryContext(ctx, query, args...)
	if err != nil {
		return err
	}
	defer rows.Close()
	for rows.Next() {
		var row logRecord
		if err := rows.Scan(&row.Id, &row.ProjectId, &row.Timestamp, &row.TraceId, &row.SpanId, &row.TraceFlags,
			&row.SeverityText, &row.SeverityNumber, &row.ServiceName, &row.Body,
			&row.ResourceSchemaUrl, &row.ResourceAttributes,
			&row.ScopeSchemaUrl, &row.ScopeName, &row.ScopeVersion, &row.ScopeAttributes,
			&row.LogAttributes); err != nil {
			return err
		}
		record := row.toModel()
		if err := fn(&record); err != nil {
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
		groups[i] = "CAST(" + logqlFieldExpr(f) + " AS VARCHAR)"
	}
	selectGroups, groupBy := "", ""
	if len(groups) > 0 {
		selectGroups = ", " + strings.Join(groups, ", ")
		groupBy = ", " + strings.Join(groups, ", ")
	}
	query := `SELECT CAST((epoch_ns(timestamp) - ? + ? - 1) // ? AS BIGINT) AS bucket` + selectGroups + `,
		CAST(COUNT(*) AS BIGINT), CAST(SUM(strlen(body)) AS BIGINT)
	FROM log_records WHERE ` + where + `
	GROUP BY bucket` + groupBy
	args = append([]any{q.Origin.UnixNano(), q.BucketNs, q.BucketNs}, args...)
	rows, err := db.TelemetryDB.QueryContext(ctx, query, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []shared.LogQLCountRow
	for rows.Next() {
		row := shared.LogQLCountRow{Values: make([]string, len(groups))}
		dest := []any{&row.Bucket}
		for i := range row.Values {
			dest = append(dest, &row.Values[i])
		}
		dest = append(dest, &row.Count, &row.Bytes)
		if err := rows.Scan(dest...); err != nil {
			return nil, err
		}
		out = append(out, row)
	}
	return out, rows.Err()
}

func logqlWhere(f shared.LogQLFilter) (string, []any) {
	clauses := []string{"project_id = ?", "timestamp > ?", "timestamp <= ?"}
	args := []any{f.ProjectId, f.After.UTC(), f.Until.UTC()}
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
		clauses = append(clauses, "strpos(body, ?) > 0")
		args = append(args, s)
	}
	for _, s := range f.LineExcludes {
		clauses = append(clauses, "strpos(body, ?) = 0")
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
			values = append(values, code)
		}
	default:
		for _, v := range c.Values {
			values = append(values, v)
		}
	}
	return values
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
	return "COALESCE(NULLIF(json_extract_string(resource_attributes, " + path + "), ''), NULLIF(json_extract_string(log_attributes, " + path + "), ''), NULLIF(json_extract_string(scope_attributes, " + path + "), ''), '')"
}
