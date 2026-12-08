//go:build transactional_pg

package synthetics

import (
	"context"
	"database/sql"
	"testing"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/dbtest"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
)

func TestStopCancelsPostgresStatementAndReleasesEarlierClaim(t *testing.T) {
	dbtest.SetupPostgres(t, "../migrations/pg")
	e := newLocalExecutor()
	ctx, cancel := context.WithTimeout(t.Context(), 8*time.Second)
	defer cancel()
	now := time.Now().UTC()
	repo := transactional.CheckRunRepository
	ids, err := db.ExecuteTransaction(func(tx *sql.Tx) ([2]int, error) {
		var ids [2]int
		project, err := transactional.ProjectRepository.Create(tx, "monitor", "opentelemetry")
		if err != nil {
			return ids, err
		}
		check, err := transactional.SyntheticCheckRepository.Create(tx, &models.SyntheticCheck{ProjectId: project.Id, Name: "test", CheckType: models.CheckTypeHttp, Enabled: true, Config: models.JSONText("{}"), CurrentStatus: models.CheckStatusUnknown, NextRunAt: now, CreatedAt: now, UpdatedAt: now})
		if err != nil {
			return ids, err
		}
		for i := range ids {
			ids[i], err = repo.Enqueue(tx, &models.CheckRun{CheckId: check, ProjectId: project.Id, CheckType: models.CheckTypeHttp, Status: models.CheckRunQueued, ScheduledFor: now, ExpiresAt: now.Add(time.Minute), CreatedAt: now})
			if err != nil {
				return ids, err
			}
		}
		if won, err := repo.Claim(tx, ids[0], e.owner, now); err != nil || !won {
			if err == nil {
				t.Error("could not seed earlier claim")
			}
			return ids, err
		}
		return ids, nil
	})
	if err != nil {
		t.Fatal(err)
	}
	e.hasClaimed.Store(true)
	lock, err := db.DB.BeginTx(ctx, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer lock.Rollback()
	if _, err := lock.ExecContext(ctx, "SELECT id FROM check_runs WHERE id=$1 FOR UPDATE", ids[1]); err != nil {
		t.Fatal(err)
	}
	var pid int
	if err := lock.QueryRowContext(ctx, "SELECT pg_backend_pid()").Scan(&pid); err != nil {
		t.Fatal(err)
	}
	finished := make(chan error, 1)
	go func() { _, _, err := e.claimBatch(ctx, now, [3]string{models.CheckTypeHttp}); finished <- err }()
	for {
		var blocked bool
		err := db.DB.QueryRowContext(ctx, "SELECT EXISTS (SELECT 1 FROM pg_stat_activity WHERE $1 = ANY(pg_blocking_pids(pid)))", pid).Scan(&blocked)
		if err != nil {
			t.Fatal(err)
		}
		if blocked {
			break
		}
		time.Sleep(time.Millisecond)
	}
	e.stop(ctx)
	select {
	case err := <-finished:
		if err != nil {
			t.Fatalf("cancelled claim returned %v", err)
		}
	case <-ctx.Done():
		t.Fatal("claim was still waiting for the PostgreSQL row lock")
	}
	var status string
	if err := db.DB.QueryRowContext(ctx, "SELECT status FROM check_runs WHERE id=$1", ids[0]).Scan(&status); err != nil || status != models.CheckRunQueued {
		t.Fatalf("earlier claim = %q, err = %v", status, err)
	}
}
