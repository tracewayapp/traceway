//go:build telemetry_ch

// Keep suggestions within the same predicates used by the ClickHouse row query.
package clickhouse

import (
	"context"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/chdb"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
)

func suggest(ctx context.Context, s shared.FilterSuggestion, source shared.SuggestionSource, from string, args []any) ([]string, error) {
	q, args, err := s.Query(source, shared.ClickHouseSuggestions, from, args)
	if err != nil {
		return nil, err
	}
	rows, err := chdb.Conn.Query(ctx, q+otelReadSettings, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	return shared.ReadSuggestions(rows)
}

func (r *logRecordRepository) Suggest(ctx context.Context, p shared.LogSearchParams, s shared.FilterSuggestion) ([]string, error) {
	where, args := r.buildWhere(p)
	return suggest(ctx, s, shared.LogSuggestions, "log_records WHERE "+where, args)
}

func (r *otelSpanRepository) Suggest(ctx context.Context, p shared.OtelSpanSearch, s shared.FilterSuggestion) ([]string, error) {
	from, args := shared.OtelChartSource(p, "", clickhouseSearchDialect)
	return suggest(ctx, s, shared.SpanSuggestions, from, args)
}

func (r *sessionRepository) Suggest(ctx context.Context, project uuid.UUID, from, to time.Time, search string, filters []shared.SessionAttributeFilter, s shared.FilterSuggestion) ([]string, error) {
	extra, args := buildSessionFilterClause(search, filters)
	return suggest(ctx, s, shared.SessionSuggestions, "sessions FINAL WHERE project_id = ? AND started_at >= ? AND started_at <= ?"+extra, append([]any{project, from, to}, args...))
}

func (r *endpointRepository) Suggest(ctx context.Context, project uuid.UUID, endpoint string, from, to time.Time, search string, filters []shared.SessionAttributeFilter, s shared.FilterSuggestion) ([]string, error) {
	extra, args := buildEndpointFilterClause(search, filters)
	return suggest(ctx, s, shared.EndpointSuggestions, "endpoints_v2 WHERE project_id = ? AND endpoint = ? AND recorded_at >= ? AND recorded_at <= ?"+extra, append([]any{project, endpoint, from, to}, args...))
}
