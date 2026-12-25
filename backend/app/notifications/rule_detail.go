package notifications

import (
	"context"
	"database/sql"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
)

// loadRuleDetail returns what a rule remembers between evaluations, exactly as
// stored, or "" when it remembers nothing yet.
func loadRuleDetail(ctx context.Context, ruleId int) (string, error) {
	state, err := db.ExecuteTransactionContext(ctx, func(tx *sql.Tx) (*models.NotificationRuleState, error) {
		return transactional.NotificationRuleStateRepository.Find(tx, ruleId)
	})
	if err != nil || state == nil {
		return "", err
	}
	return state.Detail, nil
}

// swapRuleDetail replaces what loadRuleDetail returned, unless another instance
// did first. As a guard it commits with the alert that reports the change, so a
// change whose alert was not sent is found again by the next evaluation.
func swapRuleDetail(ruleId int, previous, next string) dispatchGuard {
	return func(tx *sql.Tx) (bool, error) {
		return transactional.NotificationRuleStateRepository.SwapDetail(tx, ruleId, previous, next, time.Now().UTC())
	}
}
