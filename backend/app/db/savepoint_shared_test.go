package db_test

import (
	"database/sql"
	"errors"
	"slices"
	"testing"

	"github.com/tracewayapp/traceway/backend/v2/app/db"
)

// exerciseSavepointRetry runs against either main-DB engine. The duplicate
// insert matters on PostgreSQL, where a failed statement aborts the whole
// transaction until the savepoint is rolled back.
func exerciseSavepointRetry(t *testing.T, conn *sql.DB) {
	t.Helper()
	tx, err := conn.Begin()
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Rollback()
	if _, err := tx.Exec("CREATE TEMP TABLE savepoint_probe (n INTEGER PRIMARY KEY)"); err != nil {
		t.Fatal(err)
	}
	if _, err := tx.Exec("INSERT INTO savepoint_probe (n) VALUES (1)"); err != nil {
		t.Fatal(err)
	}

	calls := 0
	failed, err := db.SavepointRetry(tx, "probe_fails", 2, func() error {
		calls++
		if _, err := tx.Exec("INSERT INTO savepoint_probe (n) VALUES (2)"); err != nil {
			return err
		}
		_, err := tx.Exec("INSERT INTO savepoint_probe (n) VALUES (1)")
		return err
	})
	if err != nil || failed == nil || calls != 2 {
		t.Fatalf("failing fn: failed=%v err=%v calls=%d, want an fn error after 2 calls", failed, err, calls)
	}

	calls = 0
	failed, err = db.SavepointRetry(tx, "probe_recovers", 2, func() error {
		calls++
		if _, err := tx.Exec("INSERT INTO savepoint_probe (n) VALUES (3)"); err != nil {
			return err
		}
		if calls == 1 {
			return errors.New("first attempt fails after writing")
		}
		return nil
	})
	if err != nil || failed != nil || calls != 2 {
		t.Fatalf("recovering fn: failed=%v err=%v calls=%d", failed, err, calls)
	}

	failed, err = db.SavepointRetry(tx, "probe_outer", 1, func() error {
		if _, err := tx.Exec("INSERT INTO savepoint_probe (n) VALUES (5)"); err != nil {
			return err
		}
		inner, err := db.SavepointRetry(tx, "probe_inner", 2, func() error {
			_, err := tx.Exec("INSERT INTO savepoint_probe (n) VALUES (1)")
			return err
		})
		if err != nil {
			return err
		}
		if inner == nil {
			return errors.New("the duplicate insert succeeded")
		}
		return nil
	})
	if err != nil || failed != nil {
		t.Fatalf("nested savepoints: failed=%v err=%v", failed, err)
	}

	if _, err := tx.Exec("INSERT INTO savepoint_probe (n) VALUES (4)"); err != nil {
		t.Fatalf("transaction unusable after a failed savepoint: %v", err)
	}
	rows, err := tx.Query("SELECT n FROM savepoint_probe ORDER BY n")
	if err != nil {
		t.Fatal(err)
	}
	defer rows.Close()
	var got []int
	for rows.Next() {
		var n int
		if err := rows.Scan(&n); err != nil {
			t.Fatal(err)
		}
		got = append(got, n)
	}
	if err := rows.Err(); err != nil {
		t.Fatal(err)
	}
	if want := []int{1, 3, 4, 5}; !slices.Equal(got, want) {
		t.Fatalf("rows = %v, want %v", got, want)
	}
}
