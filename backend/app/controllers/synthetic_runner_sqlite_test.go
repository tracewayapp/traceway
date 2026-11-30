//go:build !transactional_pg && !telemetry_ch && !telemetry_duckdb

package controllers

import (
	"context"
	"database/sql"
	"encoding/base64"
	"errors"
	"net/http"
	"net/http/httptest"
	"slices"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/dbtest"
	"github.com/tracewayapp/traceway/backend/v2/app/middleware"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
	"github.com/tracewayapp/traceway/backend/v2/app/storage"
	"github.com/tracewayapp/traceway/backend/v2/app/synthetics"
)

type recordingStore struct{ written, deleted []string }

func (s *recordingStore) Write(_ context.Context, key string, _ []byte) error {
	s.written = append(s.written, key)
	return nil
}

func (s *recordingStore) Read(context.Context, string) ([]byte, error) { return nil, nil }

func (s *recordingStore) Delete(_ context.Context, key string) error {
	s.deleted = append(s.deleted, key)
	return nil
}

// A runner retries a result the server could not store. The screenshot and
// output of each failed attempt would otherwise stay in storage with nothing
// pointing at them.
func TestRunnerResultDeletesAttachmentsOfAnUnstoredRun(t *testing.T) {
	dbtest.SetupSQLite(t)
	store := &recordingStore{}
	previous := storage.Store
	storage.Store = store
	t.Cleanup(func() { storage.Store = previous })
	storeFails := true
	synthetics.RegisterTransitionWriter(func(*sql.Tx, synthetics.StateTransition) (func(), error) {
		if storeFails {
			return nil, errors.New("main DB unavailable")
		}
		return nil, nil
	})
	t.Cleanup(func() { synthetics.RegisterTransitionWriter(nil) })

	now := time.Now().UTC()
	runId, err := db.ExecuteTransaction(func(tx *sql.Tx) (int, error) {
		project, err := transactional.ProjectRepository.Create(tx, "runner test", "gin")
		if err != nil {
			return 0, err
		}
		check := &models.SyntheticCheck{ProjectId: project.Id, Name: "checkout", CheckType: models.CheckTypeBrowser, Enabled: true, IntervalSeconds: 60, TimeoutSeconds: 30, Config: []byte("{}"), FailureThreshold: 1, CurrentStatus: models.CheckStatusUp, NextRunAt: now.Add(time.Hour), CreatedAt: now, UpdatedAt: now}
		if check.Id, err = transactional.SyntheticCheckRepository.Create(tx, check); err != nil {
			return 0, err
		}
		id, err := transactional.CheckRunRepository.Enqueue(tx, &models.CheckRun{CheckId: check.Id, ProjectId: project.Id, CheckType: check.CheckType, Status: models.CheckRunQueued, ScheduledFor: now, ExpiresAt: now.Add(time.Minute), CreatedAt: now})
		if err != nil {
			return 0, err
		}
		_, err = transactional.CheckRunRepository.Claim(tx, id, runnerClaimedBy("runner-1"), now)
		return id, err
	})
	if err != nil {
		t.Fatal(err)
	}

	post := func() int {
		body := `{"status":"down","errorMessage":"timeout","screenshotBase64":"` + base64.StdEncoding.EncodeToString([]byte("png")) + `","outputTail":"page crashed"}`
		rec := httptest.NewRecorder()
		c, _ := gin.CreateTestContext(rec)
		c.Request = httptest.NewRequest(http.MethodPost, "/api/runners/results/"+strconv.Itoa(runId), strings.NewReader(body))
		c.Params = gin.Params{{Key: "runId", Value: strconv.Itoa(runId)}}
		c.Set(middleware.RunnerContextKey, &models.SyntheticRunner{Name: "runner-1"})
		SyntheticRunnerController.Result(c)
		return rec.Code
	}

	if code := post(); code != http.StatusInternalServerError {
		t.Fatalf("status = %d, want 500 while the run cannot be stored", code)
	}
	if len(store.written) != 2 || !slices.Equal(store.deleted, store.written) {
		t.Fatalf("written %q, deleted %q; want both attachments deleted", store.written, store.deleted)
	}

	storeFails = false
	store.written, store.deleted = nil, nil
	if code := post(); code != http.StatusOK {
		t.Fatalf("retry status = %d, want 200", code)
	}
	if len(store.written) != 2 || len(store.deleted) != 0 {
		t.Fatalf("written %q, deleted %q; a stored run keeps its attachments", store.written, store.deleted)
	}
}
