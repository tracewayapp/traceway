package promquery

import (
	"context"
	"database/sql"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
)

// LoadRegistry reads the registry within ctx's deadline: the read changes
// nothing, so a query that timed out or was abandoned need not wait for the main
// DB's connection.
func LoadRegistry(ctx context.Context, projectId uuid.UUID) ([]*models.MetricRegistry, error) {
	return db.ExecuteCancellableTransaction(ctx, func(tx *sql.Tx) ([]*models.MetricRegistry, error) {
		return transactional.MetricRegistryRepository.FindByProject(db.BindTransaction(ctx, tx), projectId)
	})
}

func Counters(registry []*models.MetricRegistry) map[string]bool {
	counters := make(map[string]bool)
	for _, r := range registry {
		if r.MetricType == models.MetricTypeCounter {
			counters[r.Name] = true
		}
	}
	return counters
}
