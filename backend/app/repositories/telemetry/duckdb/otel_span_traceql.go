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
	StartNs:   "start_time_unix_nano",
	Version:   "otlp",
	Columns:   "trace_id, span_id, parent_span_id, duration, otlp",
}

// StreamTraceQL hands the stored spans a TraceQL query reads to fn one at a time.
func (r *otelSpanRepository) StreamTraceQL(ctx context.Context, sel shared.TraceQLSelect, fn func(shared.TraceQLSpanRow) error) error {
	query, args := sel.SQL(duckdbTraceQLDialect)
	return sqlitetypes.StreamTraceQL(ctx, query, args, fn)
}
