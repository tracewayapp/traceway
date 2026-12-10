//go:build !telemetry_ch && !telemetry_duckdb

package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"strconv"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/sqlitetypes"
)

type otelSpanRepository struct{}

var sqliteOtelCodec = shared.OtelValueCodec{
	UUID:   func(id uuid.UUID) any { return id.String() },
	Time:   func(t time.Time) any { return sqlitetypes.NewSQLiteTime(t) },
	Nanos:  func(n uint64) any { return strconv.FormatUint(n, 10) },
	Uint32: func(n uint32) any { return int64(n) },
}

func appendSQLiteOtelValues(args []any, span models.OtelSpan, groups shared.OtelSpanGroups) ([]any, error) {
	row, err := shared.NewOtelSpanRow(span, groups)
	if err != nil {
		return nil, err
	}
	text, err := row.TextValues()
	if err != nil {
		return nil, err
	}
	args = row.AppendScalarValues(args, sqliteOtelCodec)
	return append(args, text...), nil
}

func (r *otelSpanRepository) InsertAsync(ctx context.Context, spans []models.OtelSpan) (int, error) {
	rejected, err := r.InsertWithRejections(ctx, spans)
	return len(rejected), err
}

func (r *otelSpanRepository) InsertWithRejections(ctx context.Context, spans []models.OtelSpan) ([]shared.SpanOwner, error) {
	return r.PrepareInsert(spans).InsertWithRejections(ctx)
}

func (r *otelSpanRepository) PrepareInsert(spans []models.OtelSpan) shared.SpanInsert {
	groups := shared.OtelSpanGroups{}
	var rejected []shared.SpanOwner
	rows := make([][]any, 0, len(spans))
	for _, span := range spans {
		values, err := appendSQLiteOtelValues(nil, span, groups)
		if err != nil {
			shared.RecordRejectedOtelSpan(err)
			rejected = append(rejected, shared.SpanOwner{ProjectId: span.ProjectId, TraceId: span.TraceId, SpanId: span.SpanId})
			continue
		}
		rows = append(rows, values)
	}
	return shared.SpanInsert{Rejected: rejected, Write: func(ctx context.Context) ([]shared.SpanOwner, error) {
		return nil, insertRows(ctx, rows, shared.SpansTable, shared.OtelTextStorageColumns, func(args []any, row *[]any) []any {
			return append(args, *row...)
		})
	}}
}

var OtelSpanRepository = &otelSpanRepository{}

func scanSqliteTopology(rows *sql.Rows, withPreviews bool) ([]models.OtelSpan, error) {
	result := make([]models.OtelSpan, 0)
	for rows.Next() {
		var span models.OtelSpan
		var nanos string
		var recordedAt sqlitetypes.SQLiteTime
		columns := []any{&span.ProjectId, &span.TraceId, &span.SpanId, &span.ParentSpanId,
			&span.Name, &span.Duration, &span.SpanKind, &span.StatusCode, &span.ServiceName, &span.ScopeName, &nanos, &recordedAt}
		if withPreviews {
			columns = append(columns, &span.DbStatement, &span.HttpStatus)
		}
		if err := rows.Scan(columns...); err != nil {
			return nil, err
		}
		nanoValue, err := strconv.ParseUint(nanos, 10, 64)
		if err != nil {
			return nil, err
		}
		span.StartTime = shared.OtelNanosToTime(nanoValue)
		span.RecordedAt = recordedAt.Time
		result = append(result, span)
	}
	return result, rows.Err()
}

func (r *otelSpanRepository) FindTraceTopology(ctx context.Context, lookups []shared.SpanLookup, fromUnixNano uint64) ([]models.OtelSpan, error) {
	if len(lookups) == 0 {
		return nil, nil
	}
	query, args := shared.OtelTopologyQuery(lookups, false, fromUnixNano, sqliteOtelCodec.Time)
	rows, err := db.TelemetryDB.QueryContext(ctx, query, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	return scanSqliteTopology(rows, false)
}

const sqliteStatementPreview = `substr(coalesce(json_extract(span_attributes, '$."db.query.text"'), json_extract(span_attributes, '$."db.statement"'), ''), 1, 240)`

const sqliteHttpStatus = `substr(coalesce(nullif(json_extract(span_attributes, '$."http.response.status_code"'), ''), json_extract(span_attributes, '$."http.status_code"'), ''), 1, 8)`

func (r *otelSpanRepository) FindTraceOutline(ctx context.Context, lookups []shared.SpanLookup) ([]models.OtelSpan, error) {
	query, args := shared.OtelOutlineQuery(lookups, false, sqliteStatementPreview, sqliteHttpStatus, sqliteOtelCodec.Time)
	rows, err := db.TelemetryDB.QueryContext(ctx, query, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	return scanSqliteTopology(rows, true)
}

func (r *otelSpanRepository) FindSpanAttributes(ctx context.Context, lookup shared.SpanLookup, spanIds []string, limits shared.OtelAttributeLimits) (map[string]shared.OtelSpanAttributes, error) {
	args := []any{lookup.ProjectId.String(), lookup.TraceId}
	for _, id := range spanIds {
		args = append(args, id)
	}
	predicate := "project_id = ? AND trace_id = ? AND span_id IN (" + shared.OtelPlaceholders(len(spanIds)) + ")"
	predicate, args = shared.OtelWindowPredicate(predicate, args, []shared.SpanLookup{lookup}, sqliteOtelCodec.Time)
	rows, err := db.TelemetryDB.QueryContext(ctx, shared.OtelAttributeQuery("span_attributes", "length(CAST(span_attributes AS BLOB))", "CAST(start_time_unix_nano AS INTEGER)", predicate, shared.OtelTextWinnerOrder, limits), args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	return shared.ScanOtelAttributeRows(rows)
}

func (r *otelSpanRepository) IsReadLimitError(error) bool { return false }

const sqliteSpanAttribute = `json_extract(span_attributes, '$."' || ? || '"')`

var sqliteSearchDialect = shared.OtelSearchDialect{
	WinnerOrder:    shared.OtelTextWinnerOrder,
	Project:        func(id uuid.UUID) any { return id.String() },
	Time:           sqliteOtelCodec.Time,
	Trace:          func(_ uuid.UUID, traceId string) (string, any) { return "trace_id = ?", traceId },
	NameLike:       "INSTR(LOWER(name), LOWER(?)) > 0",
	AttributeValue: sqliteSpanAttribute,
	AttributeHas:   sqliteSpanAttribute + " IS NOT NULL",
	Contains:       func(text string) string { return "INSTR(LOWER(" + text + "), LOWER(?)) > 0" },
	StartOrder:     "CAST(start_time_unix_nano AS INTEGER)",
	Bucket:         epochBucket,
	Count:          "COUNT(*)",
	CountIf:        sumIf,
}

func (r *otelSpanRepository) Search(ctx context.Context, search shared.OtelSpanSearch) ([]models.OtelSpan, uint64, error) {
	page, pageArgs, count, countArgs := shared.OtelSearchQueries(search, sqliteSearchDialect)
	var total uint64
	if err := db.TelemetryDB.QueryRowContext(ctx, count, countArgs...).Scan(&total); err != nil {
		return nil, 0, err
	}
	rows, err := db.TelemetryDB.QueryContext(ctx, page, pageArgs...)
	if err != nil {
		return nil, 0, err
	}
	defer rows.Close()
	spans, err := scanSqliteTopology(rows, false)
	return spans, total, err
}

func (r *otelSpanRepository) Services(ctx context.Context, project uuid.UUID, from, to time.Time) ([]string, error) {
	query, args := shared.OtelServicesQuery(project, from, to, sqliteSearchDialect)
	rows, err := db.TelemetryDB.QueryContext(ctx, query, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	services := make([]string, 0)
	for rows.Next() {
		var service string
		if err := rows.Scan(&service); err != nil {
			return nil, err
		}
		services = append(services, service)
	}
	return services, rows.Err()
}

func (r *otelSpanRepository) FindOTLP(ctx context.Context, project uuid.UUID, traceID, spanID string, at time.Time) ([]byte, error) {
	ctx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	var value []byte
	from, to := shared.TraceWindowBounds(at.UTC())
	err := db.TelemetryDB.QueryRowContext(ctx, "SELECT otlp FROM "+shared.SpansTable+" WHERE project_id = ? AND trace_id = ? AND span_id = ? AND recorded_at >= ? AND recorded_at <= ? ORDER BY "+shared.OtelTextWinnerOrder+" LIMIT 1", project.String(), traceID, spanID, sqliteOtelCodec.Time(from), sqliteOtelCodec.Time(to)).Scan(&value)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	return value, nil
}

// FindSessionClientSpans returns the requests a browser session made in a time window (CLIENT spans), oldest first.
// It reads through idx_spans_v2_session.
func (r *otelSpanRepository) FindSessionClientSpans(ctx context.Context, q shared.SessionBreadcrumbQuery) ([]shared.SessionSpan, error) {
	rows, err := db.TelemetryDB.QueryContext(ctx, sessionClientSpansQuery(q.Order()),
		q.ProjectId.String(), q.SessionId, sqliteOtelCodec.Time(q.From), sqliteOtelCodec.Time(q.To), q.Limit)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	spans := []shared.SessionSpan{}
	for rows.Next() {
		var span shared.SessionSpan
		var nanos string
		var duration int64
		if err := rows.Scan(&span.TraceId, &span.SpanId, &span.Name, &nanos, &duration, &span.StatusCode,
			&span.Method, &span.URL, &span.HTTPStatus, &span.ErrorType); err != nil {
			return nil, err
		}
		start, err := strconv.ParseUint(nanos, 10, 64)
		if err != nil {
			return nil, err
		}
		span.StartTime = shared.OtelNanosToTime(start)
		span.Duration = time.Duration(duration)
		spans = append(spans, span)
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	return shared.SessionBreadcrumbsChronological(q, spans), nil
}

func sessionClientSpansQuery(order string) string {
	return `SELECT trace_id, span_id, name, start_time_unix_nano, duration, status_code,
			COALESCE(json_extract(span_attributes, '$."http.request.method"'), ''),
			COALESCE(json_extract(span_attributes, '$."url.full"'), ''),
			COALESCE(json_extract(span_attributes, '$."http.response.status_code"'), ''),
			COALESCE(json_extract(span_attributes, '$."error.type"'), '')
		FROM spans_v2
		WHERE project_id = ? AND json_extract(span_attributes, '$."session.id"') = ?
			AND recorded_at >= ? AND recorded_at <= ? AND span_kind = 3
		ORDER BY CAST(start_time_unix_nano AS INTEGER) ` + order + ` LIMIT ?`
}
