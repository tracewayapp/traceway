//go:build telemetry_duckdb

package duckdb

import (
	"context"
	"database/sql"
	"database/sql/driver"
	"errors"
	"strings"
	"time"

	"github.com/duckdb/duckdb-go/v2"
	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
)

type otelSpanRepository struct{}

var duckdbOtelCodec = shared.OtelValueCodec{
	UUID:   func(id uuid.UUID) any { return id.String() },
	Time:   func(t time.Time) any { return t.UTC() },
	Nanos:  func(n uint64) any { return n },
	Uint32: func(n uint32) any { return int64(n) },
}

func duckdbOtelValues(span models.OtelSpan, groups shared.OtelSpanGroups) ([]driver.Value, error) {
	row, err := shared.NewOtelSpanRow(span, groups)
	if err != nil {
		return nil, err
	}
	values := row.ScalarValues(duckdbOtelCodec)
	text, err := row.TextValues()
	if err != nil {
		return nil, err
	}
	values = append(append(values, text...), shared.OtelKey(span.ProjectId, span.TraceId))
	driverValues := make([]driver.Value, len(values))
	for i, value := range values {
		driverValues[i] = value
	}
	return driverValues, nil
}

func (r *otelSpanRepository) InsertAsync(ctx context.Context, spans []models.OtelSpan) (int, error) {
	rejected, err := r.InsertWithRejections(ctx, spans)
	return len(rejected), err
}

func (r *otelSpanRepository) InsertWithRejections(ctx context.Context, spans []models.OtelSpan) ([]shared.SpanOwner, error) {
	return r.PrepareInsert(spans).InsertWithRejections(ctx)
}

type duckdbOtelRow struct {
	owner  shared.SpanOwner
	values []driver.Value
}

// PrepareInsert refuses the spans that cannot be encoded. The appender can still drop a row while writing,
// and Write reports those.
func (r *otelSpanRepository) PrepareInsert(spans []models.OtelSpan) shared.SpanInsert {
	var rejected []shared.SpanOwner
	groups, rows := shared.OtelSpanGroups{}, make([]duckdbOtelRow, 0, len(spans))
	for _, span := range spans {
		owner := shared.SpanOwner{ProjectId: span.ProjectId, TraceId: span.TraceId, SpanId: span.SpanId}
		values, err := duckdbOtelValues(span, groups)
		if err != nil {
			captureDroppedRow(shared.SpansTable, err)
			rejected = append(rejected, owner)
			continue
		}
		rows = append(rows, duckdbOtelRow{owner: owner, values: values})
	}
	if len(rows) == 0 {
		return shared.SpanInsert{Rejected: rejected, Write: shared.NothingToWrite}
	}
	return shared.SpanInsert{Rejected: rejected, Write: func(ctx context.Context) ([]shared.SpanOwner, error) {
		if err := db.ReserveDuckDBSpans(ctx, int64(len(rows))); err != nil {
			db.RecordTelemetryInsertFailure()
			return nil, err
		}
		var dropped []shared.SpanOwner
		unwritten := len(rows)
		err := withAppenderColumns(ctx, shared.SpansTable, strings.Split(shared.OtelTextStorageColumns+", trace_key", ", "), func(appender *duckdb.Appender) {
			for _, row := range rows {
				if err := appender.AppendRow(row.values...); err != nil {
					captureDroppedRow(shared.SpansTable, err)
					dropped = append(dropped, row.owner)
				}
			}
			// A failed Close can leave earlier chunks committed. Count rows
			// accepted by the appender until the next startup recount.
			unwritten = len(dropped)
		})
		db.ReleaseDuckDBSpans(int64(unwritten))
		if err != nil {
			return nil, err
		}
		return dropped, nil
	}}
}

var OtelSpanRepository = &otelSpanRepository{}

func scanDuckdbTopology(rows *sql.Rows, withPreviews bool) ([]models.OtelSpan, error) {
	result := make([]models.OtelSpan, 0)
	for rows.Next() {
		var span models.OtelSpan
		var nanos uint64
		columns := []any{&span.ProjectId, &span.TraceId, &span.SpanId, &span.ParentSpanId,
			&span.Name, &span.Duration, &span.SpanKind, &span.StatusCode, &span.ServiceName, &span.ScopeName, &nanos, &span.RecordedAt}
		if withPreviews {
			columns = append(columns, &span.DbStatement, &span.HttpStatus)
		}
		if err := rows.Scan(columns...); err != nil {
			return nil, err
		}
		span.StartTime = shared.OtelNanosToTime(nanos)
		result = append(result, span)
	}
	return result, rows.Err()
}

func (r *otelSpanRepository) FindTraceTopology(ctx context.Context, lookups []shared.SpanLookup, fromUnixNano uint64) ([]models.OtelSpan, error) {
	if len(lookups) == 0 {
		return nil, nil
	}
	query, args := shared.OtelTopologyQuery(lookups, true, fromUnixNano, duckdbOtelCodec.Time)
	rows, err := db.TelemetryDB.QueryContext(ctx, query, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	return scanDuckdbTopology(rows, false)
}

const duckdbStatementPreview = `substr(coalesce(json_extract_string(span_attributes, '$."db.query.text"'), json_extract_string(span_attributes, '$."db.statement"'), ''), 1, 240)`

const duckdbHttpStatus = `substr(coalesce(nullif(json_extract_string(span_attributes, '$."http.response.status_code"'), ''), json_extract_string(span_attributes, '$."http.status_code"'), ''), 1, 8)`

func (r *otelSpanRepository) FindTraceOutline(ctx context.Context, lookups []shared.SpanLookup) ([]models.OtelSpan, error) {
	query, args := shared.OtelOutlineQuery(lookups, true, duckdbStatementPreview, duckdbHttpStatus, duckdbOtelCodec.Time)
	rows, err := db.TelemetryDB.QueryContext(ctx, query, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	return scanDuckdbTopology(rows, true)
}

func (r *otelSpanRepository) FindSpanAttributes(ctx context.Context, lookup shared.SpanLookup, spanIds []string, limits shared.OtelAttributeLimits) (map[string]shared.OtelSpanAttributes, error) {
	args := []any{shared.OtelKey(lookup.ProjectId, lookup.TraceId)}
	for _, id := range spanIds {
		args = append(args, id)
	}
	predicate := "trace_key = ? AND span_id IN (" + shared.OtelPlaceholders(len(spanIds)) + ")"
	predicate, args = shared.OtelWindowPredicate(predicate, args, []shared.SpanLookup{lookup}, duckdbOtelCodec.Time)
	rows, err := db.TelemetryDB.QueryContext(ctx, shared.OtelAttributeQuery("span_attributes", "octet_length(encode(span_attributes))", "start_time_unix_nano", predicate, shared.OtelTextWinnerOrder, limits), args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	return shared.ScanOtelAttributeRows(rows)
}

func (r *otelSpanRepository) IsReadLimitError(error) bool { return false }

const duckdbSpanAttribute = `json_extract_string(span_attributes, '$."' || ? || '"')`

var duckdbSearchDialect = shared.OtelSearchDialect{
	WinnerOrder: shared.OtelTextWinnerOrder,
	Project:     func(id uuid.UUID) any { return id.String() },
	Time:        duckdbOtelCodec.Time,
	Trace: func(project uuid.UUID, traceHex string) (string, any) {
		return "trace_key = ?", shared.OtelKey(project, traceHex)
	},
	NameLike:       "contains(lower(name), lower(?))",
	AttributeValue: duckdbSpanAttribute,
	AttributeHas:   duckdbSpanAttribute + " IS NOT NULL",
	Contains:       func(text string) string { return "contains(lower(" + text + "), lower(?))" },
	StartOrder:     "start_time_unix_nano",
	Bucket:         epochBucket,
	Count:          "CAST(COUNT(*) AS BIGINT)",
	CountIf:        sumIf,
}

func (r *otelSpanRepository) Search(ctx context.Context, search shared.OtelSpanSearch) ([]models.OtelSpan, uint64, error) {
	page, pageArgs, count, countArgs := shared.OtelSearchQueries(search, duckdbSearchDialect)
	var total uint64
	if err := db.TelemetryDB.QueryRowContext(ctx, count, countArgs...).Scan(&total); err != nil {
		return nil, 0, err
	}
	rows, err := db.TelemetryDB.QueryContext(ctx, page, pageArgs...)
	if err != nil {
		return nil, 0, err
	}
	defer rows.Close()
	spans, err := scanDuckdbTopology(rows, false)
	return spans, total, err
}

func (r *otelSpanRepository) Services(ctx context.Context, project uuid.UUID, from, to time.Time) ([]string, error) {
	query, args := shared.OtelServicesQuery(project, from, to, duckdbSearchDialect)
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
	err := db.TelemetryDB.QueryRowContext(ctx, "SELECT otlp FROM "+shared.SpansTable+" WHERE trace_key = ? AND span_id = ? AND recorded_at >= ? AND recorded_at <= ? ORDER BY "+shared.OtelTextWinnerOrder+" LIMIT 1", shared.OtelKey(project, traceID), spanID, from.UTC(), to.UTC()).Scan(&value)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	return value, nil
}

// FindSessionClientSpans returns the requests a browser session made in a time window (CLIENT spans), oldest first.
func (r *otelSpanRepository) FindSessionClientSpans(ctx context.Context, q shared.SessionBreadcrumbQuery) ([]shared.SessionSpan, error) {
	rows, err := db.TelemetryDB.QueryContext(ctx, `SELECT trace_id, span_id, name, start_time_unix_nano, duration, status_code,
			COALESCE(json_extract_string(span_attributes, '$."http.request.method"'), ''),
			COALESCE(json_extract_string(span_attributes, '$."url.full"'), ''),
			COALESCE(json_extract_string(span_attributes, '$."http.response.status_code"'), ''),
			COALESCE(json_extract_string(span_attributes, '$."error.type"'), '')
		FROM spans_v2
		WHERE project_id = ? AND json_extract_string(span_attributes, '$."session.id"') = ?
			AND recorded_at >= ? AND recorded_at <= ? AND span_kind = 3
		ORDER BY start_time_unix_nano `+q.Order()+` LIMIT ?`,
		q.ProjectId.String(), q.SessionId, duckdbOtelCodec.Time(q.From), duckdbOtelCodec.Time(q.To), q.Limit)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	spans := []shared.SessionSpan{}
	for rows.Next() {
		var span shared.SessionSpan
		var start uint64
		var duration int64
		var status int64
		if err := rows.Scan(&span.TraceId, &span.SpanId, &span.Name, &start, &duration, &status,
			&span.Method, &span.URL, &span.HTTPStatus, &span.ErrorType); err != nil {
			return nil, err
		}
		span.StartTime = shared.OtelNanosToTime(start)
		span.Duration = time.Duration(duration)
		span.StatusCode = int32(status)
		spans = append(spans, span)
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	return shared.SessionBreadcrumbsChronological(q, spans), nil
}
