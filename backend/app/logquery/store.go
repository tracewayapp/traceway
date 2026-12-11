package logquery

import (
	"context"

	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
)

// Store reads log records for a query.
type Store interface {
	// StreamLogs hands the records a filter selects to fn, one at a time, until fn
	// returns an error, which StreamLogs then returns.
	StreamLogs(ctx context.Context, sel shared.LogQLSelect, fn func(*models.LogRecord) error) error
	CountLogs(ctx context.Context, q shared.LogQLCount) ([]shared.LogQLCountRow, error)
}

type telemetryStore struct{}

func (telemetryStore) StreamLogs(ctx context.Context, sel shared.LogQLSelect, fn func(*models.LogRecord) error) error {
	return telemetry.LogRecordRepository.StreamLogQL(ctx, sel, fn)
}

func (telemetryStore) CountLogs(ctx context.Context, q shared.LogQLCount) ([]shared.LogQLCountRow, error) {
	return telemetry.LogRecordRepository.CountLogQL(ctx, q)
}

// DefaultStore reads the configured telemetry backend.
var DefaultStore Store = telemetryStore{}
