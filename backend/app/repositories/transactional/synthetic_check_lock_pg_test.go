//go:build transactional_pg

package transactional

import (
	"database/sql"
	"errors"
	"net/url"
	"os"
	"testing"
	"time"

	"github.com/lib/pq"
	"github.com/tracewayapp/lit/v2"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
)

// Two results of one monitor must not decide a transition from the same
// state, while the scheduler must still be able to queue the monitor's next run.
func TestSyntheticCheckForUpdateLocksOnlyTheTransitionPostgres(t *testing.T) {
	host := os.Getenv("TEST_POSTGRES_HOST")
	if host == "" {
		t.Skip("TEST_POSTGRES_HOST not set")
	}
	params := url.Values{"host": {host}, "sslmode": {"disable"}}
	if port := os.Getenv("TEST_POSTGRES_PORT"); port != "" {
		params.Set("port", port)
	}
	dsn := url.URL{Scheme: "postgres", User: url.UserPassword(os.Getenv("TEST_POSTGRES_USERNAME"), os.Getenv("TEST_POSTGRES_PASSWORD")), Path: "/" + os.Getenv("TEST_POSTGRES_DATABASE"), RawQuery: params.Encode()}
	conn, err := sql.Open("postgres", dsn.String())
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	db.Driver = lit.PostgreSQL
	models.Init(db.Driver)

	setup, err := conn.Begin()
	if err != nil {
		t.Fatal(err)
	}
	project, err := ProjectRepository.Create(setup, "monitor lock test", "gin")
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC()
	check := &models.SyntheticCheck{ProjectId: project.Id, Name: "probe", CheckType: models.CheckTypeHttp, Enabled: true, IntervalSeconds: 60, TimeoutSeconds: 5, Config: []byte("{}"), FailureThreshold: 1, CurrentStatus: models.CheckStatusUp, NextRunAt: now, CreatedAt: now, UpdatedAt: now}
	if check.Id, err = SyntheticCheckRepository.Create(setup, check); err != nil {
		t.Fatal(err)
	}
	if err := setup.Commit(); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { conn.Exec("DELETE FROM projects WHERE id = $1", project.Id) })

	holder, err := conn.Begin()
	if err != nil {
		t.Fatal(err)
	}
	defer holder.Rollback()
	if locked, err := SyntheticCheckRepository.FindByIdForUpdate(holder, check.Id); err != nil || locked == nil {
		t.Fatalf("lock check: %v", err)
	}

	withLockTimeout := func(fn func(*sql.Tx) error) error {
		tx, err := conn.Begin()
		if err != nil {
			t.Fatal(err)
		}
		defer tx.Rollback()
		if _, err := tx.Exec("SET LOCAL lock_timeout = '300ms'"); err != nil {
			t.Fatal(err)
		}
		return fn(tx)
	}

	err = withLockTimeout(func(tx *sql.Tx) error {
		_, err := CheckRunRepository.Enqueue(tx, &models.CheckRun{CheckId: check.Id, ProjectId: project.Id, CheckType: check.CheckType, Status: models.CheckRunQueued, ScheduledFor: now, ExpiresAt: now.Add(time.Minute), CreatedAt: now})
		return err
	})
	if err != nil {
		t.Fatalf("queueing a run must not wait on the transition lock: %v", err)
	}

	err = withLockTimeout(func(tx *sql.Tx) error {
		_, err := SyntheticCheckRepository.FindByIdForUpdate(tx, check.Id)
		return err
	})
	var pqErr *pq.Error
	if !errors.As(err, &pqErr) || pqErr.Code != "55P03" {
		t.Fatalf("a second transition must wait for the first, got %v", err)
	}
}
