package notifications

import (
	"context"
	"database/sql"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
)

// loadRuleState returns what a rule remembers between evaluations. Its Detail is
// "" when it remembers nothing yet. Load it before measuring: the guards below
// refuse a state that changed since it was loaded, so a measurement older than
// another instance's alert cannot act on that alert.
func loadRuleState(ctx context.Context, ruleId int) (models.NotificationRuleState, error) {
	state, err := db.ExecuteTransactionContext(ctx, func(tx *sql.Tx) (*models.NotificationRuleState, error) {
		return transactional.NotificationRuleStateRepository.Find(tx, ruleId)
	})
	if err != nil || state == nil {
		return models.NotificationRuleState{}, err
	}
	return *state, nil
}

// swapRuleDetail replaces the Detail of a state loadRuleState returned, unless another
// instance did first. As a guard it commits with the alert that reports the change, so a
// change whose alert was not sent is found again by the next evaluation.
func swapRuleDetail(ruleId int, previous models.NotificationRuleState, next string) dispatchGuard {
	return func(tx *sql.Tx, _ evaluatedRule) (bool, error) {
		return transactional.NotificationRuleStateRepository.SwapDetail(tx, ruleId, previous, next, time.Now().UTC())
	}
}
