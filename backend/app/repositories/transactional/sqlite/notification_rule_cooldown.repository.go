//go:build !transactional_pg

package sqlite

import (
	"database/sql"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional/shared"

	"github.com/tracewayapp/lit/v2"
)

const minCooldownTokenAge = 24 * time.Hour

type notificationRuleCooldownRepository struct{}

// Claim starts a cooldown unless one is still running, and returns the running
// one if so. An empty token is the cooldown of the whole rule. The caller must
// hold the rule's row lock (NotificationRuleRepository.FindByIdForUpdate): that
// is what lets only one of several instances claim.
func (r *notificationRuleCooldownRepository) Claim(tx *sql.Tx, ruleId int, token string, cooldown time.Duration, now time.Time) (running *models.NotificationRuleCooldown, err error) {
	key := cooldownTokenKey(token)
	row, err := r.find(tx, ruleId, key)
	if err != nil {
		return nil, err
	}
	if row != nil && models.CoolingDown(&row.LastFiredAt, cooldown, now) {
		return row, nil
	}
	_, err = execAffected(tx, "INSERT INTO notification_rule_cooldowns (rule_id, token_key, last_fired_at) VALUES (:rule_id, :key, :now) ON CONFLICT(rule_id, token_key) DO UPDATE SET last_fired_at = EXCLUDED.last_fired_at",
		lit.P{"rule_id": ruleId, "key": key, "now": now.UTC()})
	return nil, err
}

// LastFired returns when the whole rule last alerted, or nil if it never did.
func (r *notificationRuleCooldownRepository) LastFired(tx *sql.Tx, ruleId int) (*time.Time, error) {
	row, err := r.find(tx, ruleId, "")
	if row == nil {
		return nil, err
	}
	return &row.LastFiredAt, err
}

func (r *notificationRuleCooldownRepository) find(tx *sql.Tx, ruleId int, key string) (*models.NotificationRuleCooldown, error) {
	return lit.SelectSingleNamed[models.NotificationRuleCooldown](
		tx,
		"SELECT id, rule_id, token_key, last_fired_at FROM notification_rule_cooldowns WHERE rule_id = :rule_id AND token_key = :key",
		lit.P{"rule_id": ruleId, "key": key},
	)
}

func (r *notificationRuleCooldownRepository) DeleteByRule(tx *sql.Tx, ruleId int) error {
	return lit.DeleteNamed(db.Driver, tx, "DELETE FROM notification_rule_cooldowns WHERE rule_id = :rule_id", lit.P{"rule_id": ruleId})
}

// PruneTokens deletes the per-token cooldowns no rule can still be waiting on.
// There is one per error, trace name or conversation that ever alerted; a
// rule-wide cooldown is one row per rule and stays.
func (r *notificationRuleCooldownRepository) PruneTokens(tx *sql.Tx, now time.Time) (int64, error) {
	var longestMinutes int64
	if err := tx.QueryRow("SELECT COALESCE(MAX(cooldown_minutes), 0) FROM notification_rules").Scan(&longestMinutes); err != nil {
		return 0, err
	}
	keep := max(time.Duration(longestMinutes)*time.Minute, minCooldownTokenAge)
	query, args, err := lit.ParseNamedQuery(db.Driver, "DELETE FROM notification_rule_cooldowns WHERE token_key <> '' AND last_fired_at < :before", lit.P{"before": now.Add(-keep).UTC()})
	if err != nil {
		return 0, err
	}
	result, err := tx.Exec(query, args...)
	if err != nil {
		return 0, err
	}
	return result.RowsAffected()
}

// cooldownTokenKey hashes the token because conversation ids and trace names
// come from clients: they can exceed an index entry or hold invalid UTF-8.
func cooldownTokenKey(token string) string {
	if token == "" {
		return ""
	}
	return shared.HashAuthToken(token)
}

var NotificationRuleCooldownRepository = &notificationRuleCooldownRepository{}
