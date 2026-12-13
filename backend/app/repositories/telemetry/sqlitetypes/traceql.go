package sqlitetypes

import (
	"context"

	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
)

func TraceQLIds(ids []string) []any {
	args := make([]any, len(ids))
	for i, id := range ids {
		args[i] = id
	}
	return args
}

// StreamTraceQL reads the columns trace_id, span_id, duration, version, payload.
// Both embedded backends store the payload whole.
func StreamTraceQL(ctx context.Context, query string, args []any, fn func(shared.TraceQLSpanRow) error) error {
	rows, err := db.TelemetryDB.QueryContext(ctx, query, args...)
	if err != nil {
		return err
	}
	defer rows.Close()
	for rows.Next() {
		var row shared.TraceQLSpanRow
		if err := rows.Scan(&row.TraceId, &row.SpanId, &row.Duration, &row.Version, &row.Payload); err != nil {
			return err
		}
		if err := fn(row); err != nil {
			return err
		}
	}
	return rows.Err()
}

func TraceQLTraceIds(ctx context.Context, query string, args []any) ([]string, error) {
	rows, err := db.TelemetryDB.QueryContext(ctx, query, args...)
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
