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

// PruneTokens deletes the per-token cooldowns that are over, which is one per
// error, trace name or conversation that ever alerted. A rule-wide cooldown is
// one row per rule and stays.
func (r *notificationRuleCooldownRepository) PruneTokens(tx *sql.Tx, now time.Time) (int64, error) {
	settings, err := tokenCooldownSettings(tx)
	if err != nil {
		return 0, err
	}
	var pruned int64
	for _, minutes := range settings {
		keep := max(models.CooldownDuration(minutes), minCooldownTokenAge)
		query, args, err := lit.ParseNamedQuery(db.Driver, "DELETE FROM notification_rule_cooldowns WHERE token_key <> '' AND last_fired_at < :before AND rule_id IN (SELECT id FROM notification_rules WHERE cooldown_minutes = :minutes)",
			lit.P{"before": now.Add(-keep).UTC(), "minutes": minutes})
		if err != nil {
			return pruned, err
		}
		result, err := tx.Exec(query, args...)
		if err != nil {
			return pruned, err
		}
		affected, err := result.RowsAffected()
		if err != nil {
			return pruned, err
		}
		pruned += affected
	}
	return pruned, nil
}

// tokenCooldownSettings returns the distinct cooldowns, in minutes, of the rules
// that have per-token rows.
func tokenCooldownSettings(tx *sql.Tx) ([]int, error) {
	rows, err := tx.Query("SELECT DISTINCT r.cooldown_minutes FROM notification_rules r JOIN notification_rule_cooldowns d ON d.rule_id = r.id WHERE d.token_key <> ''")
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var settings []int
	for rows.Next() {
		var minutes int
		if err := rows.Scan(&minutes); err != nil {
			return nil, err
		}
		settings = append(settings, minutes)
	}
	return settings, rows.Err()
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
