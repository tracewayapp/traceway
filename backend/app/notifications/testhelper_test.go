package notifications

import (
	"context"
	"database/sql"
	"encoding/json"
	"testing"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
)

func inTx[T any](t *testing.T, fn func(tx *sql.Tx) (T, error)) T {
	t.Helper()
	result, err := db.ExecuteTransaction(fn)
	if err != nil {
		t.Fatal(err)
	}
	return result
}

func commitGuard(t *testing.T, guard dispatchGuard) bool {
	t.Helper()
	return inTx(t, func(tx *sql.Tx) (bool, error) { return guard(tx, evaluatedRule{}) })
}

func stubRulePager(t *testing.T, pager func(tx *sql.Tx, rule *models.NotificationRuleWithChannel, msg Message) (bool, error)) {
	t.Helper()
	previous := rulePager
	rulePager = func(tx *sql.Tx, _ json.RawMessage, rule *models.NotificationRuleWithChannel, msg Message) (bool, error) {
		return pager(tx, rule, msg)
	}
	t.Cleanup(func() { rulePager = previous })
}

// evaluateAndCommit evaluates a rule and commits what it found, as a dispatch
// that succeeds does.
func evaluateAndCommit(t *testing.T, evaluate RuleEvaluator, ctx context.Context, rule *models.NotificationRule, projectId uuid.UUID) (*EvalResult, error) {
	t.Helper()
	result, err := evaluate(ctx, rule, projectId)
	if err == nil && result.guard != nil && !commitGuard(t, result.guard) {
		t.Fatal("another evaluation already recorded this")
	}
	return result, err
}
