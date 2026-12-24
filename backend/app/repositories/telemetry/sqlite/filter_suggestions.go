//go:build !telemetry_ch && !telemetry_duckdb

// Keep suggestions within the same predicates used by the SQLite row query.
package sqlite

import (
	"context"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/lit/v2"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/sqlitetypes"
)

func suggest(ctx context.Context, s shared.FilterSuggestion, source shared.SuggestionSource, from string, args []any) ([]string, error) {
	q, args, err := s.Query(source, shared.SQLiteSuggestions, from, args)
	if err != nil {
		return nil, err
	}
	rows, err := db.TelemetryDB.QueryContext(ctx, q, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	return shared.ReadSuggestions(rows)
}
func namedSuggestions(ctx context.Context, s shared.FilterSuggestion, source shared.SuggestionSource, from string, params lit.P) ([]string, error) {
	from, args, err := lit.ParseNamedQuery(db.Driver, from, params)
	if err != nil {
		return nil, err
	}
	return suggest(ctx, s, source, from, args)
}
func (r *logRecordRepository) Suggest(ctx context.Context, p shared.LogSearchParams, s shared.FilterSuggestion) ([]string, error) {
	where, args := r.buildWhere(p)
	return namedSuggestions(ctx, s, shared.LogSuggestions, "log_records WHERE "+where, args)
}

func (r *otelSpanRepository) Suggest(ctx context.Context, p shared.OtelSpanSearch, s shared.FilterSuggestion) ([]string, error) {
	from, args := shared.OtelChartSource(p, "", sqliteSearchDialect)
	return suggest(ctx, s, shared.SpanSuggestions, from, args)
}

func (r *sessionRepository) Suggest(ctx context.Context, project uuid.UUID, from, to time.Time, search string, filters []shared.SessionAttributeFilter, s shared.FilterSuggestion) ([]string, error) {
	extra, args := buildSessionFilterClauseSQLite(search, filters)
	args["project_id"], args["start"], args["end"] = project, sqlitetypes.NewSQLiteTime(from), sqlitetypes.NewSQLiteTime(to)
	return namedSuggestions(ctx, s, shared.SessionSuggestions, "sessions WHERE project_id = :project_id AND started_at >= :start AND started_at <= :end"+extra, args)
}

func (r *endpointRepository) Suggest(ctx context.Context, project uuid.UUID, endpoint string, from, to time.Time, search string, filters []shared.SessionAttributeFilter, s shared.FilterSuggestion) ([]string, error) {
	args := lit.P{"project_id": project, "endpoint": endpoint, "from": sqlitetypes.NewSQLiteTime(from), "to": sqlitetypes.NewSQLiteTime(to)}
	extra := buildEndpointFilterClauseSQLite(search, filters, args)
	return namedSuggestions(ctx, s, shared.EndpointSuggestions, "endpoints_v2 WHERE project_id = :project_id AND endpoint = :endpoint AND recorded_at >= :from AND recorded_at <= :to"+extra, args)
}
