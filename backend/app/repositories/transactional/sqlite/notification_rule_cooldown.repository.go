//go:build !transactional_pg

package sqlite

import (
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"

	"github.com/tracewayapp/lit/v2"
)

const minCooldownTokenAge = 24 * time.Hour

type notificationRuleCooldownRepository struct{}

// Claim starts a cooldown unless one is still running, and reports whether it
// did. When it did not, lastFiredAt is the alert that started the running one.
// An empty token is the cooldown of the whole rule. The caller must hold the
// rule's row lock (NotificationRuleRepository.FindByIdForUpdate): that is what
// lets only one of several instances claim.
func (r *notificationRuleCooldownRepository) Claim(tx *sql.Tx, ruleId int, token string, cooldown time.Duration, now time.Time) (claimed bool, lastFiredAt time.Time, err error) {
	key := cooldownTokenKey(token)
	row, err := r.find(tx, ruleId, key)
	if err != nil {
		return false, time.Time{}, err
	}
	if row.CoolingDown(cooldown, now) {
		return false, row.LastFiredAt, nil
	}
	claimed, err = execAffected(tx, "INSERT INTO notification_rule_cooldowns (rule_id, token_key, last_fired_at) VALUES (:rule_id, :key, :now) ON CONFLICT(rule_id, token_key) DO UPDATE SET last_fired_at = EXCLUDED.last_fired_at",
		lit.P{"rule_id": ruleId, "key": key, "now": now.UTC()})
	return claimed, now, err
}

// FindForRule returns the cooldown of the whole rule, or nil if it never fired.
func (r *notificationRuleCooldownRepository) FindForRule(tx *sql.Tx, ruleId int) (*models.NotificationRuleCooldown, error) {
	return r.find(tx, ruleId, "")
}

func (r *notificationRuleCooldownRepository) find(tx *sql.Tx, ruleId int, key string) (*models.NotificationRuleCooldown, error) {
	return lit.SelectSingleNamed[models.NotificationRuleCooldown](
		tx,
		"SELECT id, rule_id, token_key, last_fired_at FROM notification_rule_cooldowns WHERE rule_id = :rule_id AND token_key = :key",
		lit.P{"rule_id": ruleId, "key": key},
	)
}

// FindRuleWide returns the cooldowns of whole rules, keyed by rule id.
func (r *notificationRuleCooldownRepository) FindRuleWide(tx *sql.Tx) (map[int]*models.NotificationRuleCooldown, error) {
	rows, err := lit.SelectNamed[models.NotificationRuleCooldown](
		tx,
		"SELECT id, rule_id, token_key, last_fired_at FROM notification_rule_cooldowns WHERE token_key = ''",
		lit.P{},
	)
	if err != nil {
		return nil, err
	}
	byRule := make(map[int]*models.NotificationRuleCooldown, len(rows))
	for _, row := range rows {
		byRule[row.RuleId] = row
	}
	return byRule, nil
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
	sum := sha256.Sum256([]byte(token))
	return hex.EncodeToString(sum[:])
}

var NotificationRuleCooldownRepository = &notificationRuleCooldownRepository{}
