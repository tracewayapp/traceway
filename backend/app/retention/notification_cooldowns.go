package retention

import (
	"context"
	"database/sql"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
)

const notificationCooldownsPruneInterval = 24 * time.Hour

func startNotificationCooldownsPrune(ctx context.Context) {
	startDBPruneWorker(ctx, "notification_rule_cooldowns", notificationCooldownsPruneInterval, func(tx *sql.Tx) (int64, error) {
		return transactional.NotificationRuleCooldownRepository.PruneTokens(tx, time.Now().UTC())
	})
}
