//go:build !transactional_pg

package sqlite

import (
	"database/sql"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"

	"github.com/tracewayapp/lit/v2"
)

type notificationRuleStateRepository struct{}

func (r *notificationRuleStateRepository) Find(tx *sql.Tx, ruleId int) (*models.NotificationRuleState, error) {
	return lit.SelectSingleNamed[models.NotificationRuleState](
		tx,
		"SELECT id, rule_id, firing, since, updated_at, detail FROM notification_rule_states WHERE rule_id = :rule_id",
		lit.P{"rule_id": ruleId},
	)
}

// Transition starts or ends a rule's firing episode, but only while its row is still the one the caller loaded
// (a zero previous means there was none). A recovery that was held up must not end an episode that began since.
func (r *notificationRuleStateRepository) Transition(tx *sql.Tx, ruleId int, previous models.NotificationRuleState, firing bool, now time.Time) (bool, error) {
	var since any
	if firing {
		since = now.UTC()
	}
	if previous.Id == 0 {
		return execAffected(tx, "INSERT INTO notification_rule_states (rule_id, firing, since, updated_at) VALUES (:rule_id, :firing, :since, :updated_at) ON CONFLICT(rule_id) DO NOTHING",
			lit.P{"rule_id": ruleId, "firing": firing, "since": since, "updated_at": now.UTC()})
	}
	return execAffected(tx, "UPDATE notification_rule_states SET firing = :firing, since = :since, updated_at = :updated_at WHERE id = :id AND firing <> :firing AND updated_at = :loaded_at",
		lit.P{"id": previous.Id, "firing": firing, "since": since, "loaded_at": previous.UpdatedAt.UTC(), "updated_at": now.UTC()})
}

// SwapDetail replaces what a rule remembers about its last notifications, but only while its row is still the
// one the caller loaded (a zero previous means there was none). Two instances evaluating the same rule both
// try; one swap applies, and only that instance notifies. The detail alone would not do: it can be back at an
// earlier value after others changed it.
func (r *notificationRuleStateRepository) SwapDetail(tx *sql.Tx, ruleId int, previous models.NotificationRuleState, next string, now time.Time) (bool, error) {
	if previous.Id == 0 {
		return execAffected(tx, "INSERT INTO notification_rule_states (rule_id, firing, updated_at, detail) VALUES (:rule_id, :firing, :updated_at, :next) ON CONFLICT(rule_id) DO NOTHING",
			lit.P{"rule_id": ruleId, "firing": false, "next": next, "updated_at": now.UTC()})
	}
	return execAffected(tx, "UPDATE notification_rule_states SET detail = :next, updated_at = :updated_at WHERE id = :id AND detail = :previous AND updated_at = :loaded_at",
		lit.P{"id": previous.Id, "previous": previous.Detail, "loaded_at": previous.UpdatedAt.UTC(), "next": next, "updated_at": now.UTC()})
}

func execAffected(tx *sql.Tx, namedQuery string, params lit.P) (bool, error) {
	query, args, err := lit.ParseNamedQuery(db.Driver, namedQuery, params)
	if err != nil {
		return false, err
	}
	result, err := tx.Exec(query, args...)
	if err != nil {
		return false, err
	}
	affected, err := result.RowsAffected()
	return affected > 0, err
}

func (r *notificationRuleStateRepository) Delete(tx *sql.Tx, ruleId int) error {
	return lit.DeleteNamed(db.Driver, tx, "DELETE FROM notification_rule_states WHERE rule_id = :rule_id", lit.P{"rule_id": ruleId})
}

var NotificationRuleStateRepository = &notificationRuleStateRepository{}
