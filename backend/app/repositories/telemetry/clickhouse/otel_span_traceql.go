//go:build telemetry_ch

package clickhouse

import (
	"context"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/chdb"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
)

// A TraceQL read is held by time and memory; a large sort spills to disk.
const traceQLSettings = ` SETTINGS max_execution_time=30, timeout_overflow_mode='throw', max_memory_usage=2147483648, max_bytes_before_external_sort=536870912, optimize_read_in_order=1`

var clickhouseTraceQLDialect = shared.TraceQLDialect{
	Project:   func(id uuid.UUID) any { return id },
	Time:      clickhouseOtelCodec.Time,
	Attribute: "span_attributes[?]",
	IsArray:   func(text string) string { return "startsWith(" + text + ", '[')" },
	Traces: func(_ uuid.UUID, ids []string) (string, []any) {
		return "trace_id IN (?)", []any{ids}
	},
	StartNs:   "start_time_unix_nano",
	Version:   "span_version",
	Columns:   "trace_id, span_id, duration, span_version, resource_pb, scope_pb, span_pb",
	Settings:  traceQLSettings,
	ProjectEq: "project_id = ?",
}

// StreamTraceQL hands the stored spans a TraceQL query reads to fn one at a time.
func (r *otelSpanRepository) StreamTraceQL(ctx context.Context, sel shared.TraceQLSelect, fn func(shared.TraceQLSpanRow) error) error {
	query, args := sel.SQL(clickhouseTraceQLDialect)
	rows, err := chdb.Conn.Query(ctx, query, args...)
	if err != nil {
		return err
	}
	defer rows.Close()
	for rows.Next() {
		var row shared.TraceQLSpanRow
		var version, resourcePB, scopePB, spanPB string
		if err := rows.Scan(&row.TraceId, &row.SpanId, &row.Duration, &version, &resourcePB, &scopePB, &spanPB); err != nil {
			return err
		}
		row.Version = []byte(version)
		row.Payload = shared.AssembleOtelPayload([]byte(resourcePB), []byte(scopePB), []byte(spanPB))
		if err := fn(row); err != nil {
			return err
		}
	}
	return rows.Err()
}

// TraceQLTraceIds finds the traces that hold a span a TraceQL query selects.
func (r *otelSpanRepository) TraceQLTraceIds(ctx context.Context, sel shared.TraceQLSelect) ([]string, error) {
	query, args := sel.TraceIdsSQL(clickhouseTraceQLDialect)
	rows, err := chdb.Conn.Query(ctx, query, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var ids []string
	for rows.Next() {
		var id string
		if err := rows.Scan(&id); err != nil {
			return nil, err
		}
		ids = append(ids, id)
	}
	return ids, rows.Err()
}
