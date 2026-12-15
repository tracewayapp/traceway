//go:build telemetry_duckdb

package duckdb

import (
	"context"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/sqlitetypes"
)

var duckdbTraceQLDialect = shared.TraceQLDialect{
	Project:   func(id uuid.UUID) any { return id.String() },
	Time:      duckdbOtelCodec.Time,
	Attribute: duckdbSpanAttribute,
	IsArray:   func(text string) string { return "starts_with(" + text + ", '[')" },
	Traces: func(project uuid.UUID, ids []string) (string, []any) {
		keys := make([]any, len(ids))
		for i, id := range ids {
			keys[i] = shared.OtelKey(project, id)
		}
		return "trace_key IN (" + shared.OtelPlaceholders(len(ids)) + ")", keys
	},
	StartNs:   "start_time_unix_nano",
	Version:   "otlp",
	Columns:   "trace_id, span_id, duration, otlp",
	ProjectEq: "project_id = ?",
}

// StreamTraceQL hands the stored spans a TraceQL query reads to fn one at a time.
func (r *otelSpanRepository) StreamTraceQL(ctx context.Context, sel shared.TraceQLSelect, fn func(shared.TraceQLSpanRow) error) error {
	query, args := sel.SQL(duckdbTraceQLDialect)
	return sqlitetypes.StreamTraceQL(ctx, query, args, fn)
}

// TraceQLTraceIds finds the traces that hold a span a TraceQL query selects.
func (r *otelSpanRepository) TraceQLTraceIds(ctx context.Context, sel shared.TraceQLSelect) ([]string, error) {
	query, args := sel.TraceIdsSQL(duckdbTraceQLDialect)
	return sqlitetypes.TraceQLTraceIds(ctx, query, args)
}
