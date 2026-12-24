//go:build telemetry_duckdb

package duckdb

import (
	"context"

	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
)

func querySpanStats(ctx context.Context, query string, args ...any) (shared.SpanStatRows, error) {
	return db.TelemetryDB.QueryContext(ctx, query, args...)
}

func (r *otelSpanRepository) ServiceMap(ctx context.Context, query shared.ServiceMapQuery) (*shared.ServiceMap, error) {
	return shared.LoadServiceMap(ctx, querySpanStats, query, duckdbSearchDialect)
}

func (r *otelSpanRepository) ListTraces(ctx context.Context, query shared.TraceListQuery) ([]shared.TraceListItem, int64, error) {
	return shared.LoadTraceList(ctx, querySpanStats, query, duckdbSearchDialect)
}
