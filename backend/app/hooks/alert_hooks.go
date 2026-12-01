package hooks

import (
	"database/sql"
	"sync"

	"github.com/google/uuid"
)

// Alert is a durable firing, shared by ordinary delivery and on-call pages.
type Alert struct {
	ProjectID  uuid.UUID
	DeliveryID string
	RuleType   string
	IssueHash  string
	Subject    string
	Body       string
}

// Extensions register at startup and persist their work in the firing transaction.
// External network calls belong in a worker after commit.
var alertHooks []func(*sql.Tx, Alert) error
var alertHooksMu sync.RWMutex

func RegisterAlertHook(f func(*sql.Tx, Alert) error) {
	alertHooksMu.Lock()
	defer alertHooksMu.Unlock()
	alertHooks = append(alertHooks, f)
}

func AlertFired(tx *sql.Tx, event Alert) error {
	alertHooksMu.RLock()
	registered := alertHooks
	alertHooksMu.RUnlock()
	for _, f := range registered {
		if err := f(tx, event); err != nil {
			return err
		}
	}
	return nil
}
