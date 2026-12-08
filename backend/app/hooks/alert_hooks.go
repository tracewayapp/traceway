package hooks

import (
	"database/sql"
	"fmt"
	"sync"
	"sync/atomic"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/traceway"
)

// Alert is a durable firing, shared by ordinary delivery and on-call pages.
// A rule with several channels fires once per channel, each with its own
// DeliveryID; RuleID is what those firings share.
type Alert struct {
	ProjectID  uuid.UUID
	RuleID     int
	DeliveryID string
	RuleType   string
	IssueHash  string
	Subject    string
	Body       string
}

// Extensions register at startup and persist their work in the firing transaction.
// External network calls belong in a worker after commit. Each hook runs in its
// own savepoint (AlertFired), so its error or panic undoes only its own work and
// never the customer's alert delivery.
var alertHooks []func(*sql.Tx, Alert) error
var alertHooksMu sync.RWMutex

func RegisterAlertHook(f func(*sql.Tx, Alert) error) {
	alertHooksMu.Lock()
	defer alertHooksMu.Unlock()
	alertHooks = append(alertHooks, f)
}

// AlertFired runs the registered hooks inside the firing transaction. A hook
// that fails is rolled back to its savepoint, reported and skipped, because
// the alert it rides on matters more than the extension: an error would drop
// the delivery, a panic would end the polled evaluator's goroutine (started
// once, so all polled alerting until a restart), and on Postgres a failed
// statement aborts the whole transaction until it is rolled back to a
// savepoint. The returned error means the transaction itself is unusable; it
// carries the cause with %v, not %w, so db.IsUniqueViolation never takes it
// for the caller's own conflict (openPage retries one as a lost dedup race).
func AlertFired(tx *sql.Tx, event Alert) error {
	alertHooksMu.RLock()
	registered := alertHooks
	alertHooksMu.RUnlock()
	for _, f := range registered {
		if err := runAlertHook(tx, f, event); err != nil {
			return err
		}
	}
	return nil
}

// Each call opens a savepoint of its own name: SQLite and Postgres resolve a
// reused name to the newest savepoint, so a hook that opened one by the same
// name would otherwise take the rollback of its own failure.
var alertHookCalls atomic.Uint64

func alertHookSavepoint(call uint64) string { return fmt.Sprintf("alert_hook_%d", call) }

func runAlertHook(tx *sql.Tx, f func(*sql.Tx, Alert) error, event Alert) error {
	savepoint := alertHookSavepoint(alertHookCalls.Add(1))
	if _, err := tx.Exec("SAVEPOINT " + savepoint); err != nil {
		return fmt.Errorf("opening the alert hook savepoint: %v", err)
	}
	hookErr := callAlertHook(tx, f, event)
	if hookErr == nil {
		// On Postgres this fails when the hook swallowed a failed statement:
		// the transaction is aborted until it is rolled back below.
		if _, hookErr = tx.Exec("RELEASE SAVEPOINT " + savepoint); hookErr == nil {
			return nil
		}
	}
	// Reported here, not returned: the hook's own error (a unique violation,
	// say) must not reach the caller.
	traceway.CaptureException(fmt.Errorf("alert hook failed (delivery=%s, rule=%d): %w", event.DeliveryID, event.RuleID, hookErr))
	if _, err := tx.Exec("ROLLBACK TO SAVEPOINT " + savepoint); err != nil {
		return fmt.Errorf("rolling back a failed alert hook: %v", err)
	}
	if _, err := tx.Exec("RELEASE SAVEPOINT " + savepoint); err != nil {
		return fmt.Errorf("releasing the alert hook savepoint: %v", err)
	}
	return nil
}

func callAlertHook(tx *sql.Tx, f func(*sql.Tx, Alert) error, event Alert) (err error) {
	defer func() {
		if r := recover(); r != nil {
			err = fmt.Errorf("alert hook panicked: %v", r)
		}
	}()
	return f(tx, event)
}
