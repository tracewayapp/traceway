//go:build !telemetry_ch && !telemetry_duckdb

package sqlite

import (
	"context"

	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
)

func querySpanStats(ctx context.Context, query string, args ...any) (shared.SpanStatRows, error) {
	return db.TelemetryDB.QueryContext(ctx, query, args...)
}

// SQLite reads a map about 40 times slower than the columnar stores, so it samples sooner to answer within seconds.
const sqliteServiceMapSpanBudget = 500_000

func (r *otelSpanRepository) ServiceMap(ctx context.Context, query shared.ServiceMapQuery) (*shared.ServiceMap, error) {
	if query.SpanBudget == 0 {
		query.SpanBudget = sqliteServiceMapSpanBudget
	}
	return shared.LoadServiceMap(ctx, querySpanStats, query, sqliteSearchDialect)
}

func (r *otelSpanRepository) ListTraces(ctx context.Context, query shared.TraceListQuery) ([]shared.TraceListItem, int64, error) {
	return shared.LoadTraceList(ctx, querySpanStats, query, sqliteSearchDialect)
}
