package sqlitetypes

import (
	"context"

	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
)

// Both embedded backends store attribute maps as JSON.
func StreamLogQL(ctx context.Context, query string, args []any, fn func(*models.LogRecord) error) error {
	rows, err := db.TelemetryDB.QueryContext(ctx, query, args...)
	if err != nil {
		return err
	}
	defer rows.Close()
	for rows.Next() {
		var r models.LogRecord
		var ts SQLiteTime
		if err := rows.Scan(&ts, &r.TraceId, &r.SpanId, &r.SeverityText, &r.SeverityNumber, &r.ServiceName, &r.Body,
			(*SQLiteJSONMap)(&r.ResourceAttributes), &r.ScopeName, (*SQLiteJSONMap)(&r.ScopeAttributes), (*SQLiteJSONMap)(&r.LogAttributes)); err != nil {
			return err
		}
		r.Timestamp = ts.Time
		if err := fn(&r); err != nil {
			return err
		}
	}
	return rows.Err()
}
