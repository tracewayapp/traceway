package hooks

import (
	"database/sql"
	"errors"
	"testing"

	"github.com/tracewayapp/traceway/backend/v2/app/db"
	_ "modernc.org/sqlite"
)

// openAlertDB stands in for the firing transaction's database: deliveries is
// the customer's alert, hook_rows what the hooks persist.
func openAlertDB(t *testing.T) *sql.DB {
	t.Helper()
	conn, err := sql.Open("sqlite", ":memory:")
	if err != nil {
		t.Fatal(err)
	}
	conn.SetMaxOpenConns(1)
	t.Cleanup(func() { _ = conn.Close() })
	if _, err := conn.Exec(`CREATE TABLE deliveries (id TEXT PRIMARY KEY); CREATE TABLE hook_rows (name TEXT PRIMARY KEY)`); err != nil {
		t.Fatal(err)
	}
	return conn
}

func withAlertHooks(t *testing.T, fs ...func(*sql.Tx, Alert) error) {
	t.Helper()
	alertHooksMu.Lock()
	saved := alertHooks
	alertHooks = fs
	alertHooksMu.Unlock()
	t.Cleanup(func() {
		alertHooksMu.Lock()
		alertHooks = saved
		alertHooksMu.Unlock()
	})
}

func insertHookRow(tx *sql.Tx, name string) error {
	_, err := tx.Exec(`INSERT INTO hook_rows (name) VALUES (?)`, name)
	return err
}

// fire delivers an alert the way dispatch does: the delivery row, then the
// hooks, then commit.
func fire(t *testing.T, conn *sql.DB) error {
	t.Helper()
	tx, err := conn.Begin()
	if err != nil {
		t.Fatal(err)
	}
	if _, err := tx.Exec(`INSERT INTO deliveries (id) VALUES ('delivery-1')`); err != nil {
		t.Fatal(err)
	}
	if err := AlertFired(tx, Alert{DeliveryID: "delivery-1", RuleID: 1}); err != nil {
		_ = tx.Rollback()
		return err
	}
	if err := tx.Commit(); err != nil {
		t.Fatalf("commit: %v", err)
	}
	return nil
}

func names(t *testing.T, conn *sql.DB, table string) map[string]bool {
	t.Helper()
	column := "name"
	if table == "deliveries" {
		column = "id"
	}
	rows, err := conn.Query(`SELECT ` + column + ` FROM ` + table)
	if err != nil {
		t.Fatal(err)
	}
	defer rows.Close()
	out := map[string]bool{}
	for rows.Next() {
		var name string
		if err := rows.Scan(&name); err != nil {
			t.Fatal(err)
		}
		out[name] = true
	}
	return out
}

// Without hooks (self-hosted Traceway) AlertFired runs no statement at all.
func TestAlertFired_withoutHooksTouchesNothing(t *testing.T) {
	withAlertHooks(t)
	if err := AlertFired(nil, Alert{}); err != nil {
		t.Fatalf("AlertFired without hooks = %v", err)
	}
}

// A hook that errors or panics is rolled back to its savepoint and skipped:
// the delivery commits, and the hooks after it still run.
func TestAlertFired_failingHooksNeverDropTheDelivery(t *testing.T) {
	conn := openAlertDB(t)
	withAlertHooks(t,
		func(tx *sql.Tx, _ Alert) error {
			if err := insertHookRow(tx, "erroring"); err != nil {
				return err
			}
			// A unique violation of the hook's own, which openPage would
			// otherwise retry as a lost dedup race.
			return insertHookRow(tx, "erroring")
		},
		func(tx *sql.Tx, _ Alert) error {
			if err := insertHookRow(tx, "panicking"); err != nil {
				return err
			}
			panic("hook bug")
		},
		func(tx *sql.Tx, a Alert) error { return insertHookRow(tx, "ok-"+a.DeliveryID) },
	)

	if err := fire(t, conn); err != nil {
		t.Fatalf("a failing hook failed the delivery: %v", err)
	}
	if !names(t, conn, "deliveries")["delivery-1"] {
		t.Error("the delivery was not committed")
	}
	if got := names(t, conn, "hook_rows"); len(got) != 1 || !got["ok-delivery-1"] {
		t.Errorf("hook rows = %v, want only the healthy hook's", got)
	}
}

// When the savepoint cannot be rolled back the transaction is unusable and
// AlertFired fails, but never with the hook's own unique violation.
func TestAlertFired_unusableTransactionIsNotAUniqueViolation(t *testing.T) {
	conn := openAlertDB(t)
	withAlertHooks(t, func(tx *sql.Tx, _ Alert) error {
		if _, err := tx.Exec("RELEASE SAVEPOINT " + alertHookSavepoint(alertHookCalls.Load())); err != nil {
			return err
		}
		if err := insertHookRow(tx, "dup"); err != nil {
			return err
		}
		return insertHookRow(tx, "dup")
	})

	err := fire(t, conn)
	if err == nil {
		t.Fatal("a savepoint that cannot be rolled back must fail the firing")
	}
	if db.IsUniqueViolation(err) || errors.Unwrap(err) != nil {
		t.Errorf("err = %v reads as the caller's own unique violation", err)
	}
	if len(names(t, conn, "deliveries")) != 0 {
		t.Error("the delivery committed in an unusable transaction")
	}
}

// A hook that opens a savepoint by the name core once used, writes and fails
// leaves nothing behind: core's savepoint is its own, and rolls back all of it.
func TestAlertFired_hookSavepointOfTheSameNameDoesNotKeepItsWrites(t *testing.T) {
	conn := openAlertDB(t)
	withAlertHooks(t, func(tx *sql.Tx, _ Alert) error {
		if err := insertHookRow(tx, "before"); err != nil {
			return err
		}
		if _, err := tx.Exec("SAVEPOINT alert_hook"); err != nil {
			return err
		}
		if err := insertHookRow(tx, "inside"); err != nil {
			return err
		}
		return errors.New("the hook failed")
	})
	if err := fire(t, conn); err != nil {
		t.Fatalf("a failing hook failed the delivery: %v", err)
	}
	if !names(t, conn, "deliveries")["delivery-1"] {
		t.Error("the delivery was not committed")
	}
	if got := names(t, conn, "hook_rows"); len(got) != 0 {
		t.Errorf("hook rows = %v, want none from the failed hook", got)
	}
}
