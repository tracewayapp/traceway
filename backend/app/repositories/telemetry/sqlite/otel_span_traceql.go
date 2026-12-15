//go:build !telemetry_ch && !telemetry_duckdb

package sqlite

import (
	"context"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/sqlitetypes"
)

var sqliteTraceQLDialect = shared.TraceQLDialect{
	Project:   func(id uuid.UUID) any { return id.String() },
	Time:      sqliteOtelCodec.Time,
	Attribute: sqliteSpanAttribute,
	IsArray:   func(text string) string { return "substr(" + text + ", 1, 1) = '['" },
	Traces: func(_ uuid.UUID, ids []string) (string, []any) {
		return "trace_id IN (" + shared.OtelPlaceholders(len(ids)) + ")", sqlitetypes.TraceQLIds(ids)
	},
	StartNs:   "CAST(start_time_unix_nano AS INTEGER)",
	Version:   "otlp",
	Columns:   "trace_id, span_id, duration, otlp",
	ProjectEq: "project_id = ?",
}

// StreamTraceQL hands the stored spans a TraceQL query reads to fn one at a time.
func (r *otelSpanRepository) StreamTraceQL(ctx context.Context, sel shared.TraceQLSelect, fn func(shared.TraceQLSpanRow) error) error {
	query, args := sel.SQL(sqliteTraceQLDialect)
	return sqlitetypes.StreamTraceQL(ctx, query, args, fn)
}

// TraceQLTraceIds finds the traces that hold a span a TraceQL query selects.
func (r *otelSpanRepository) TraceQLTraceIds(ctx context.Context, sel shared.TraceQLSelect) ([]string, error) {
	query, args := sel.TraceIdsSQL(sqliteTraceQLDialect)
	return sqlitetypes.TraceQLTraceIds(ctx, query, args)
}
