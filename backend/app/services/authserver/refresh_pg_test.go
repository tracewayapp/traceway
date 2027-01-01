//go:build transactional_pg

package authserver

import (
	"context"
	"database/sql"
	"errors"
	"testing"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/config"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/dbtest"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
	"github.com/tracewayapp/traceway/backend/v2/app/services"
)

func TestRemoveDuringRefreshPostgres(t *testing.T) {
	dbtest.SetupPostgres(t, "../../migrations/pg")
	config.Config.JWTSecret = "test-refresh-removal-0123456789abcdef"
	if err := services.InitJWT(); err != nil {
		t.Fatal(err)
	}
	user, err := db.ExecuteTransaction(func(tx *sql.Tx) (*models.User, error) {
		return transactional.UserRepository.Create(tx, "dev@example.com", "Dev", "x")
	})
	if err != nil {
		t.Fatal(err)
	}
	repo := transactional.RefreshTokenRepository
	if err := repo.Insert(db.DB, "original", "family", user.Id, "traceway-cli", models.ScopeRead, time.Now().Add(time.Hour)); err != nil {
		t.Fatal(err)
	}

	ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
	defer cancel()
	begin := func() (*sql.Tx, int) {
		t.Helper()
		tx, err := db.DB.BeginTx(ctx, nil)
		if err != nil {
			t.Fatal(err)
		}
		var pid int
		if err := tx.QueryRow("SELECT pg_backend_pid()").Scan(&pid); err != nil {
			t.Fatal(err)
		}
		return tx, pid
	}
	waitForBlock := func(pid int) int {
		t.Helper()
		for {
			var blocked int
			err := db.DB.QueryRowContext(ctx, "SELECT pid FROM pg_stat_activity WHERE $1 = ANY(pg_blocking_pids(pid)) LIMIT 1", pid).Scan(&blocked)
			if err == nil {
				return blocked
			}
			if !errors.Is(err, sql.ErrNoRows) {
				t.Fatalf("waiting for transaction blocked by %d: %v", pid, err)
			}
			time.Sleep(5 * time.Millisecond)
		}
	}

	// Pause rotation at the user lookup, after consuming the old token but before
	// inserting its replacement. Start the removal while that write is in flight.
	hold, holder := begin()
	defer hold.Rollback()
	if _, err := hold.Exec("LOCK TABLE users IN ACCESS EXCLUSIVE MODE"); err != nil {
		t.Fatal(err)
	}
	rotated := make(chan error, 1)
	go func() {
		_, err := RotateRefresh(ctx, "original")
		rotated <- err
	}()
	rotating := waitForBlock(holder)
	remove, remover := begin()
	defer remove.Rollback()
	removed := make(chan error, 1)
	go func() {
		ok, err := repo.RevokeFamilyOfUser(remove, "family", user.Id)
		if err == nil && !ok {
			err = errors.New("connection not found")
		}
		removed <- err
	}()
	if got := waitForBlock(rotating); got != remover {
		t.Fatalf("blocked transaction = %d, want remover %d", got, remover)
	}
	if err := hold.Commit(); err != nil {
		t.Fatal(err)
	}
	if err := <-rotated; err != nil {
		t.Fatal(err)
	}
	if err := <-removed; err != nil {
		t.Fatal(err)
	}
	if err := remove.Commit(); err != nil {
		t.Fatal(err)
	}
	if live, err := repo.IsFamilyLive(db.DB, "family"); err != nil || live {
		t.Fatalf("family live after removal = %t, err = %v", live, err)
	}
}
