package notifications

import (
	"database/sql"
	"encoding/json"
	"testing"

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

func stubRulePager(t *testing.T, pager func(tx *sql.Tx, rule *models.NotificationRuleWithChannel, msg Message) (bool, error)) {
	t.Helper()
	previous := rulePager
	rulePager = func(tx *sql.Tx, _ json.RawMessage, rule *models.NotificationRuleWithChannel, msg Message) (bool, error) {
		return pager(tx, rule, msg)
	}
	t.Cleanup(func() { rulePager = previous })
}
