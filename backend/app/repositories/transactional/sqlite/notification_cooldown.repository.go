//go:build !transactional_pg

package sqlite

import (
	"database/sql"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"

	"github.com/tracewayapp/lit/v2"
)

type notificationCooldownRepository struct{}

// Claim starts the cooldown of a rule's notification and reports whether this
// call started it, so of several instances firing the same rule only one
// sends. It commits or rolls back with the delivery, so a failed one leaves no
// cooldown behind. Callers hold the rule's row lock.
func (r *notificationCooldownRepository) Claim(tx *sql.Tx, ruleId int, token string, cooldown time.Duration, now time.Time) (bool, error) {
	err := lit.DeleteNamed(db.Driver, tx, "DELETE FROM notification_rule_cooldowns WHERE rule_id = :rule_id AND last_fired_at <= :cutoff",
		lit.P{"rule_id": ruleId, "cutoff": now.Add(-cooldown).UTC()})
	if err != nil {
		return false, err
	}
	return execAffected(tx, "INSERT INTO notification_rule_cooldowns (rule_id, dedup_key, last_fired_at) VALUES (:rule_id, :key, :now) ON CONFLICT(rule_id, dedup_key) DO NOTHING",
		lit.P{"rule_id": ruleId, "key": models.RulePageDedupKey(ruleId, token), "now": now.UTC()})
}

func (r *notificationCooldownRepository) Find(tx *sql.Tx, ruleId int, token string) (*models.NotificationCooldown, error) {
	return lit.SelectSingleNamed[models.NotificationCooldown](
		tx,
		"SELECT id, rule_id, dedup_key, last_fired_at FROM notification_rule_cooldowns WHERE rule_id = :rule_id AND dedup_key = :key",
		lit.P{"rule_id": ruleId, "key": models.RulePageDedupKey(ruleId, token)},
	)
}

func (r *notificationCooldownRepository) DeleteByRule(tx *sql.Tx, ruleId int) error {
	return lit.DeleteNamed(db.Driver, tx, "DELETE FROM notification_rule_cooldowns WHERE rule_id = :rule_id", lit.P{"rule_id": ruleId})
}

var NotificationCooldownRepository = &notificationCooldownRepository{}
