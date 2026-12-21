package sqlitetypes

import (
	"context"

	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
)

// StreamTraceQL uses the same stored protobuf bytes for the payload and retry ordering.
func StreamTraceQL(ctx context.Context, query string, args []any, fn func(shared.TraceQLSpanRow) error) error {
	rows, err := db.TelemetryDB.QueryContext(ctx, query, args...)
	if err != nil {
		return err
	}
	defer rows.Close()
	for rows.Next() {
		var row shared.TraceQLSpanRow
		if err := rows.Scan(&row.TraceId, &row.SpanId, &row.ParentSpanId, &row.Duration, &row.Payload); err != nil {
			return err
		}
		row.Version = row.Payload
		if err := fn(row); err != nil {
			return err
		}
	}
	return rows.Err()
}
