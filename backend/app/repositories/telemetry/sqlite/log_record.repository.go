//go:build !telemetry_ch && !telemetry_duckdb

package sqlite

import (
	"context"
	"fmt"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/sqlitetypes"
	"github.com/tracewayapp/traceway/backend/v2/app/traceway"
	"strings"

	"github.com/google/uuid"
	"github.com/tracewayapp/lit/v2"

	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
)

type logRecord struct {
	Id                 uuid.UUID                 `lit:"id"`
	ProjectId          uuid.UUID                 `lit:"project_id"`
	Timestamp          sqlitetypes.SQLiteTime    `lit:"timestamp"`
	TraceId            string                    `lit:"trace_id"`
	SpanId             string                    `lit:"span_id"`
	TraceFlags         uint8                     `lit:"trace_flags"`
	SeverityText       string                    `lit:"severity_text"`
	SeverityNumber     uint8                     `lit:"severity_number"`
	ServiceName        string                    `lit:"service_name"`
	Body               string                    `lit:"body"`
	ResourceSchemaUrl  string                    `lit:"resource_schema_url"`
	ResourceAttributes sqlitetypes.SQLiteJSONMap `lit:"resource_attributes"`
	ScopeSchemaUrl     string                    `lit:"scope_schema_url"`
	ScopeName          string                    `lit:"scope_name"`
	ScopeVersion       string                    `lit:"scope_version"`
	ScopeAttributes    sqlitetypes.SQLiteJSONMap `lit:"scope_attributes"`
	LogAttributes      sqlitetypes.SQLiteJSONMap `lit:"log_attributes"`
}

func init() {
	models.ExtensionModelRegistrations = append(models.ExtensionModelRegistrations, func(driver lit.Driver) {
		lit.RegisterModel[logRecord](driver)
	})
}

func (r *logRecord) toModel() models.LogRecord {
	lr := models.LogRecord{
		Id:                r.Id,
		ProjectId:         r.ProjectId,
		Timestamp:         r.Timestamp.Time,
		TraceId:           r.TraceId,
		SpanId:            r.SpanId,
		TraceFlags:        r.TraceFlags,
		SeverityText:      r.SeverityText,
		SeverityNumber:    r.SeverityNumber,
		ServiceName:       r.ServiceName,
		Body:              r.Body,
		ResourceSchemaUrl: r.ResourceSchemaUrl,
		ScopeSchemaUrl:    r.ScopeSchemaUrl,
		ScopeName:         r.ScopeName,
		ScopeVersion:      r.ScopeVersion,
	}
	if r.ResourceAttributes != nil {
		lr.ResourceAttributes = map[string]string(r.ResourceAttributes)
	}
	if r.ScopeAttributes != nil {
		lr.ScopeAttributes = map[string]string(r.ScopeAttributes)
	}
	if r.LogAttributes != nil {
		lr.LogAttributes = map[string]string(r.LogAttributes)
	}
	return lr
}

type logRecordRepository struct{}

const logRecordColumns = `id, project_id, timestamp, trace_id, span_id, trace_flags,
		severity_text, severity_number, service_name, body,
		resource_schema_url, resource_attributes,
		scope_schema_url, scope_name, scope_version, scope_attributes,
		log_attributes`

// SQLite caps a compound SELECT at 500 terms; past this many trace ids the
// page query falls back to the IN form.
const maxTraceIdBranches = 100

func (r *logRecordRepository) InsertAsync(ctx context.Context, records []models.LogRecord) error {
	return insertRows(ctx, records, "log_records", logRecordColumns,
		func(args []any, r *models.LogRecord) []any {
			return append(args, r.Id, r.ProjectId, sqlitetypes.NewSQLiteTime(r.Timestamp), r.TraceId, r.SpanId, r.TraceFlags,
				r.SeverityText, r.SeverityNumber, r.ServiceName, r.Body, r.ResourceSchemaUrl, sqlitetypes.NewSQLiteJSONMap(r.ResourceAttributes),
				r.ScopeSchemaUrl, r.ScopeName, r.ScopeVersion, sqlitetypes.NewSQLiteJSONMap(r.ScopeAttributes), sqlitetypes.NewSQLiteJSONMap(r.LogAttributes))
		})
}

func (r *logRecordRepository) Search(ctx context.Context, params shared.LogSearchParams) ([]models.LogRecord, int64, error) {
	where, args := r.buildWhere(params)

	traceIdIn := ""
	if len(params.TraceIds) > 0 {
		placeholders := make([]string, len(params.TraceIds))
		for i, tid := range params.TraceIds {
			placeholders[i] = fmt.Sprintf(":tid%d", i)
			args[fmt.Sprintf("tid%d", i)] = tid
		}
		traceIdIn = " AND trace_id IN (" + strings.Join(placeholders, ", ") + ")"
	}

	countCtx, countSpan := traceway.StartSpan(ctx, "logs.count")
	countResult, err := lit.SelectSingleNamed[models.CountResult](shared.Traced(countCtx, db.TelemetryDB),
		"SELECT COUNT(*) AS count FROM log_records WHERE "+where+traceIdIn, args)
	countSpan.End()
	if err != nil {
		return nil, 0, err
	}
	count := int64(0)
	if countResult != nil {
		count = int64(countResult.Count)
	}
	if count == 0 {
		return nil, 0, nil
	}

	orderBy := r.resolveOrderBy(params.OrderBy)
	direction := "DESC"
	if strings.EqualFold(params.SortDirection, "asc") {
		direction = "ASC"
	}

	if params.PageSize <= 0 {
		params.PageSize = 50
	}
	if params.Page <= 0 {
		params.Page = 1
	}
	offset := (params.Page - 1) * params.PageSize

	args["limit"] = params.PageSize
	args["offset"] = offset

	// An IN list over trace ids cannot serve ORDER BY from the trace index, so without sqlite_stat1 the
	// planner walks the whole time window (#353): seek each id, keep enough rows to reach the offset,
	// merge. Past the branch cap the + on the sort column forces the same index plus an in-memory sort.
	var query string
	switch {
	case len(params.TraceIds) == 0:
		query = fmt.Sprintf(`SELECT %s FROM log_records WHERE %s ORDER BY %s %s, id LIMIT :limit OFFSET :offset`,
			logRecordColumns, where, orderBy, direction)
	case len(params.TraceIds) <= maxTraceIdBranches:
		args["branch_limit"] = offset + params.PageSize
		branches := make([]string, len(params.TraceIds))
		for i := range branches {
			branches[i] = fmt.Sprintf(`SELECT * FROM (SELECT %s FROM log_records WHERE %s AND trace_id = :tid%d ORDER BY %s %s, id LIMIT :branch_limit)`,
				logRecordColumns, where, i, orderBy, direction)
		}
		query = strings.Join(branches, " UNION ALL ") + fmt.Sprintf(" ORDER BY %s %s, id LIMIT :limit OFFSET :offset", orderBy, direction)
	default:
		query = fmt.Sprintf(`SELECT %s FROM log_records WHERE %s ORDER BY +%s %s, id LIMIT :limit OFFSET :offset`,
			logRecordColumns, where+traceIdIn, orderBy, direction)
	}

	fetchCtx, fetchSpan := traceway.StartSpan(ctx, "logs.fetch")
	rows, err := lit.SelectNamed[logRecord](shared.Traced(fetchCtx, db.TelemetryDB), query, args)
	fetchSpan.End()
	if err != nil {
		return nil, 0, err
	}

	_, convertSpan := traceway.StartSpan(ctx, "logs.decode_rows")
	defer convertSpan.End()
	records := make([]models.LogRecord, 0, len(rows))
	for _, row := range rows {
		records = append(records, row.toModel())
	}
	return records, count, nil
}

// Histogram counts the logs Search would match per step-second bucket and level.
func (r *logRecordRepository) Histogram(ctx context.Context, params shared.LogSearchParams, step int64) ([]shared.LogHistogramRow, error) {
	where, args := r.buildWhere(params)
	query, positional, err := lit.ParseNamedQuery(db.Driver, fmt.Sprintf(`SELECT (CAST(strftime('%%s', timestamp) AS INTEGER) / %d) * %d AS bucket,
		%s AS level, COUNT(*) AS count
	FROM log_records WHERE %s
	GROUP BY bucket, level`, step, step, shared.LogLevelSQL, where), args)
	if err != nil {
		return nil, err
	}
	rows, err := db.TelemetryDB.QueryContext(ctx, query, positional...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []shared.LogHistogramRow
	for rows.Next() {
		var row shared.LogHistogramRow
		if err := rows.Scan(&row.Bucket, &row.Level, &row.Count); err != nil {
			return nil, err
		}
		out = append(out, row)
	}
	return out, rows.Err()
}

// CountByProject counts the logs Search would match in each project that has any.
func (r *logRecordRepository) CountByProject(ctx context.Context, params shared.LogSearchParams) (map[uuid.UUID]int64, error) {
	where, args := r.buildWhere(params)
	query, positional, err := lit.ParseNamedQuery(db.Driver, `SELECT project_id, CAST(COUNT(*) AS BIGINT) FROM log_records WHERE `+where+` GROUP BY project_id`, args)
	if err != nil {
		return nil, err
	}
	rows, err := db.TelemetryDB.QueryContext(ctx, query, positional...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	counts := make(map[uuid.UUID]int64)
	for rows.Next() {
		var project uuid.UUID
		var count int64
		if err := rows.Scan(&project, &count); err != nil {
			return nil, err
		}
		counts[project] = count
	}
	return counts, rows.Err()
}

// attributeValues is the subquery every attribute chart reads: one row per
// matching log that carries the attribute, with its bucket and its number
// (NULL when the value is not one), rendered to positional placeholders. step 0
// puts every row in bucket 0.
func (r *logRecordRepository) attributeValues(params shared.LogSearchParams, target shared.LogAttributeTarget, step int64) (string, []any, bool, error) {
	col := attrColumn(target.Scope)
	if col == "" {
		return "", nil, false, nil
	}
	where, args := r.buildWhere(params)
	args["chart_key"] = target.Key
	bucket := "0"
	if step > 0 {
		bucket = fmt.Sprintf("(CAST(strftime('%%s', timestamp) AS INTEGER) / %d) * %d", step, step)
	}
	query, positional, err := lit.ParseNamedQuery(db.Driver, fmt.Sprintf(`SELECT bucket, %s AS v
		FROM (SELECT %s AS bucket, json_extract(%s, '$."' || :chart_key || '"') AS raw
			FROM log_records WHERE %s)
		WHERE raw IS NOT NULL`, chartNumber, bucket, col, where), args)
	return query, positional, err == nil, err
}

// AttributeStats summarises the numeric values of one attribute per step-second
// bucket of the logs Search would match (step 0: one row for the whole range).
func (r *logRecordRepository) AttributeStats(ctx context.Context, params shared.LogSearchParams, target shared.LogAttributeTarget, step int64) ([]shared.ChartStatsRow, error) {
	values, args, ok, err := r.attributeValues(params, target, step)
	if !ok {
		return nil, err
	}
	return queryChartStats(ctx, values, args)
}

// AttributeBins counts the numeric values of one attribute per bin.
func (r *logRecordRepository) AttributeBins(ctx context.Context, params shared.LogSearchParams, target shared.LogAttributeTarget, binning shared.ChartBinning) ([]shared.ChartBinRow, error) {
	values, args, ok, err := r.attributeValues(params, target, 0)
	if !ok {
		return nil, err
	}
	return queryChartBins(ctx, values, args, binning)
}

func (r *logRecordRepository) FindByTraceId(ctx context.Context, projectId uuid.UUID, traceId string) ([]models.LogRecord, error) {
	rows, err := lit.SelectNamed[logRecord](shared.Traced(ctx, db.TelemetryDB),
		`SELECT `+logRecordColumns+` FROM log_records
		WHERE project_id = :project_id AND trace_id = :trace_id
		ORDER BY timestamp ASC`,
		lit.P{"project_id": projectId, "trace_id": traceId})
	if err != nil {
		return nil, err
	}

	records := make([]models.LogRecord, 0, len(rows))
	for _, row := range rows {
		records = append(records, row.toModel())
	}
	return records, nil
}

func (r *logRecordRepository) VisitorPaths(ctx context.Context, q shared.VisitorPathQuery) (shared.VisitorPaths, error) {
	extraRows, attributes, extraArgs := q.VisitorPathExtraRows("?", sqlitetypes.NewSQLiteTime(q.From), "COALESCE(log_attributes, '')")
	query := `SELECT session_id, event_name, route, timestamp < ?, ` + attributes + `
		FROM (
			SELECT id, timestamp, json_extract(log_attributes, '$."session.id"') AS session_id,
				COALESCE(json_extract(log_attributes, '$."event.name"'), '') AS event_name, log_attributes,
				COALESCE(json_extract(log_attributes, '$."http.route"'), '') AS route
			FROM log_records
			WHERE project_id = ? AND timestamp >= ? AND timestamp < ?
		) AS events
		WHERE session_id <> '' AND
			((event_name = 'page_view' AND trim(route) <> '')
			 OR event_name IN ('session.start', 'session.end')` + extraRows + `)
		ORDER BY timestamp, event_name = 'session.end', id
		LIMIT ?`
	args := []any{sqlitetypes.NewSQLiteTime(q.From), q.ProjectId, sqlitetypes.NewSQLiteTime(q.Lookback()), sqlitetypes.NewSQLiteTime(q.To)}
	args = append(args, extraArgs...)
	rows, err := db.TelemetryDB.QueryContext(ctx, query, append(args, shared.VisitorPathReadLimit+1)...)
	if err != nil {
		return shared.VisitorPaths{}, err
	}
	defer rows.Close()
	return shared.ReadVisitorPaths(rows, q)
}

// FindBySessionId returns a browser session's log records in a time window, oldest first: its console lines,
// navigation, clicks and custom events. Without statistics the planner prefers (project_id, timestamp), which also
// serves the ORDER BY but reads every log of the project in the window, so the session index is named.
func (r *logRecordRepository) FindBySessionId(ctx context.Context, q shared.SessionBreadcrumbQuery) ([]models.LogRecord, error) {
	rows, err := lit.SelectNamed[logRecord](shared.Traced(ctx, db.TelemetryDB), sessionLogRecordsQuery(q.Order()),
		lit.P{"project_id": q.ProjectId, "session_id": q.SessionId, "from": sqlitetypes.NewSQLiteTime(q.From), "to": sqlitetypes.NewSQLiteTime(q.To), "limit": q.Limit})
	if err != nil {
		return nil, err
	}
	records := make([]models.LogRecord, 0, len(rows))
	for _, row := range rows {
		records = append(records, row.toModel())
	}
	return shared.SessionBreadcrumbsChronological(q, records), nil
}

func sessionLogRecordsQuery(order string) string {
	return `SELECT ` + logRecordColumns + ` FROM log_records INDEXED BY idx_log_records_session
		WHERE project_id = :project_id AND json_extract(log_attributes, '$."session.id"') = :session_id
			AND timestamp >= :from AND timestamp <= :to
			AND COALESCE(json_extract(log_attributes, '$."event.name"'), '') NOT IN (` + shared.SessionTimelineSkippedEventsSQL + `)
		ORDER BY timestamp ` + order + ` LIMIT :limit`
}

func (r *logRecordRepository) buildWhere(params shared.LogSearchParams) (string, lit.P) {
	clauses := []string{"project_id = :project_id", "timestamp >= :from", "timestamp <= :to"}
	args := lit.P{
		"project_id": params.ProjectId,
		"from":       sqlitetypes.NewSQLiteTime(params.FromDate),
		"to":         sqlitetypes.NewSQLiteTime(params.ToDate),
	}
	if len(params.ProjectIds) > 0 {
		placeholders := make([]string, len(params.ProjectIds))
		for i, id := range params.ProjectIds {
			key := fmt.Sprintf("project%d", i)
			placeholders[i] = ":" + key
			args[key] = id
		}
		clauses[0] = "project_id IN (" + strings.Join(placeholders, ", ") + ")"
	}

	if params.MinSeverity > 0 {
		clauses = append(clauses, "severity_number >= :min_severity")
		args["min_severity"] = params.MinSeverity
	}
	if params.ServiceName != "" {
		clauses = append(clauses, params.ServiceOp.LogText("service_name", ":service_name"))
		args["service_name"] = params.ServiceName
	}
	if params.TraceId != "" {
		clauses = append(clauses, params.TraceIdOp.Compare("trace_id = :trace_id", ""))
		args["trace_id"] = params.TraceId
	}
	if params.SpanId != "" {
		clauses = append(clauses, params.SpanIdOp.Compare("span_id = :span_id", ""))
		args["span_id"] = params.SpanId
	}
	if params.ScopeName != "" {
		clauses = append(clauses, params.ScopeOp.LogText("scope_name", ":scope_name"))
		args["scope_name"] = params.ScopeName
	}
	if params.Body != "" {
		clauses = append(clauses, params.BodyOp.Compare("body = :body", ""))
		args["body"] = params.Body
	}
	for i, f := range params.FieldFilters {
		key := fmt.Sprintf("field%d", i)
		if condition := f.LogCondition(":" + key); condition != "" {
			clauses = append(clauses, condition)
			args[key] = f.Value
		}
	}

	for i, f := range params.AttributeFilters {
		col := attrColumn(f.Scope)
		if col == "" {
			continue
		}
		keyPH := fmt.Sprintf("attr_k%d", i)
		valPH := fmt.Sprintf("attr_v%d", i)
		if f.Exists {
			check := "IS NOT NULL"
			if f.Exclude {
				check = "IS NULL"
			}
			clauses = append(clauses, fmt.Sprintf("json_extract(%s, '$.\"' || :%s || '\"') %s", col, keyPH, check))
			args[keyPH] = f.Key
			continue
		}
		if f.Contains {
			// Case-insensitive substring match. COALESCE keeps the negated
			// form true for rows that don't carry the attribute at all
			// (json_extract yields NULL there, and INSTR on NULL is NULL).
			expr := fmt.Sprintf("INSTR(LOWER(COALESCE(json_extract(%s, '$.\"' || :%s || '\"'), '')), LOWER(:%s))", col, keyPH, valPH)
			if f.Exclude {
				clauses = append(clauses, expr+" = 0")
			} else {
				clauses = append(clauses, expr+" > 0")
			}
		} else if f.Exclude {
			// COALESCE keeps rows that don't carry the attribute at all
			// (json_extract yields NULL there, and NULL != value is NULL).
			clauses = append(clauses,
				fmt.Sprintf("COALESCE(json_extract(%s, '$.\"' || :%s || '\"'), '') != :%s", col, keyPH, valPH))
		} else {
			clauses = append(clauses,
				fmt.Sprintf("json_extract(%s, '$.\"' || :%s || '\"') = :%s", col, keyPH, valPH))
		}
		args[keyPH] = f.Key
		args[valPH] = f.Value
	}

	if params.Search != "" {
		switch params.SearchType {
		case "service":
			clauses = append(clauses, "INSTR(LOWER(service_name), LOWER(:search)) > 0")
			args["search"] = params.Search
		case "trace":
			if _, exists := args["trace_id"]; !exists || params.TraceIdOp == "!=" {
				clauses = append(clauses, "trace_id = :search")
				args["search"] = params.Search
			}
		default:
			clauses = append(clauses, "INSTR(LOWER(body), LOWER(:search)) > 0")
			args["search"] = params.Search
		}
	}

	return strings.Join(clauses, " AND "), args
}

func attrColumn(scope string) string {
	switch scope {
	case "resource":
		return "resource_attributes"
	case "scope":
		return "scope_attributes"
	case "log":
		return "log_attributes"
	default:
		return ""
	}
}

func (r *logRecordRepository) resolveOrderBy(orderBy string) string {
	allowed := map[string]string{
		"timestamp":       "timestamp",
		"severity_number": "severity_number",
		"service_name":    "service_name",
	}
	if col, ok := allowed[orderBy]; ok {
		return col
	}
	return "timestamp"
}

var LogRecordRepository = &logRecordRepository{}
