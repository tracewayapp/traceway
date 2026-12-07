//go:build !transactional_pg && !telemetry_ch && !telemetry_duckdb

package synthetics

import (
	"context"
	"database/sql"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/lit/v2"
	"github.com/tracewayapp/traceway/backend/v2/app/config"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/dbtest"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
	"github.com/tracewayapp/traceway/backend/v2/app/storage"
)

func setupSyntheticsDB(t *testing.T) uuid.UUID {
	t.Helper()
	dbtest.SetupSQLite(t)
	t.Cleanup(func() { transitionWriter = nil })

	project, err := db.ExecuteTransaction(func(tx *sql.Tx) (*models.Project, error) {
		return transactional.ProjectRepository.Create(tx, "synthetics-test", "gin")
	})
	if err != nil {
		t.Fatalf("create project: %v", err)
	}
	return project.Id
}

func createTestCheck(t *testing.T, projectId uuid.UUID, checkType string, config string, intervalSeconds int, failureThreshold int, nextRunAt time.Time) *models.SyntheticCheck {
	t.Helper()
	check := &models.SyntheticCheck{
		ProjectId:        projectId,
		Name:             "test check",
		CheckType:        checkType,
		Enabled:          true,
		IntervalSeconds:  intervalSeconds,
		TimeoutSeconds:   5,
		Config:           models.JSONText(config),
		FailureThreshold: failureThreshold,
		CurrentStatus:    models.CheckStatusUnknown,
		NextRunAt:        nextRunAt,
		CreatedAt:        time.Now().UTC(),
		UpdatedAt:        time.Now().UTC(),
	}
	id, err := db.ExecuteTransaction(func(tx *sql.Tx) (int, error) {
		return transactional.SyntheticCheckRepository.Create(tx, check)
	})
	if err != nil {
		t.Fatalf("create check: %v", err)
	}
	check.Id = id
	return check
}

func reloadCheck(t *testing.T, id int) *models.SyntheticCheck {
	t.Helper()
	check, err := db.ExecuteTransaction(func(tx *sql.Tx) (*models.SyntheticCheck, error) {
		return transactional.SyntheticCheckRepository.FindById(tx, id)
	})
	if err != nil || check == nil {
		t.Fatalf("reload check %d: %v", id, err)
	}
	return check
}

func allRuns(t *testing.T) []*models.CheckRun {
	t.Helper()
	runs, err := db.ExecuteTransaction(func(tx *sql.Tx) ([]*models.CheckRun, error) {
		return lit.SelectNamed[models.CheckRun](
			tx,
			"SELECT id, check_id, project_id, check_type, status, scheduled_for, expires_at, claimed_at, claimed_by, created_at FROM check_runs ORDER BY id ASC",
			lit.P{},
		)
	})
	if err != nil {
		t.Fatalf("list runs: %v", err)
	}
	return runs
}

func checkResults(t *testing.T, projectId uuid.UUID, checkId int) []*models.CheckResultEntry {
	t.Helper()
	results, _, err := telemetry.CheckResultRepository.FindByCheck(context.Background(), projectId, checkId, nil, nil, "", 1, 100)
	if err != nil {
		t.Fatalf("list check results: %v", err)
	}
	return results
}

func httpConfig(url string, extra string) string {
	if extra != "" {
		extra = "," + extra
	}
	return fmt.Sprintf(`{"url":%q,"method":"GET","followRedirects":true,"assertions":{}%s}`, url, extra)
}

func TestScheduleEnqueuesDueChecksOnce(t *testing.T) {
	projectId := setupSyntheticsDB(t)
	now := time.Now().UTC()
	check := createTestCheck(t, projectId, models.CheckTypeHttp, httpConfig("http://example.invalid", ""), 60, 1, now.Add(-time.Minute))

	ScheduleOnce(context.Background(), now)

	runs := allRuns(t)
	if len(runs) != 1 {
		t.Fatalf("expected 1 queued run, got %d", len(runs))
	}
	if runs[0].Status != models.CheckRunQueued || runs[0].CheckId != check.Id {
		t.Fatalf("unexpected run %+v", runs[0])
	}
	wantExpiry := now.Add(60 * time.Second)
	if !runs[0].ExpiresAt.Equal(wantExpiry) {
		t.Errorf("expires_at = %s, want %s", runs[0].ExpiresAt, wantExpiry)
	}
	reloaded := reloadCheck(t, check.Id)
	if !reloaded.NextRunAt.Equal(now.Add(60 * time.Second)) {
		t.Errorf("next_run_at = %s, want %s", reloaded.NextRunAt, now.Add(60*time.Second))
	}

	// The same tick must not double-enqueue.
	ScheduleOnce(context.Background(), now)
	if runs := allRuns(t); len(runs) != 1 {
		t.Fatalf("expected still 1 run after second tick, got %d", len(runs))
	}
}

func TestScheduleSkipsDisabledChecks(t *testing.T) {
	projectId := setupSyntheticsDB(t)
	now := time.Now().UTC()
	check := createTestCheck(t, projectId, models.CheckTypeHttp, httpConfig("http://example.invalid", ""), 60, 1, now.Add(-time.Minute))
	check.Enabled = false
	if _, err := db.ExecuteTransaction(func(tx *sql.Tx) (struct{}, error) {
		return struct{}{}, transactional.SyntheticCheckRepository.Update(tx, check)
	}); err != nil {
		t.Fatalf("disable check: %v", err)
	}

	ScheduleOnce(context.Background(), now)
	if runs := allRuns(t); len(runs) != 0 {
		t.Fatalf("expected no runs for a disabled check, got %d", len(runs))
	}
}

func TestAllowPrivateTargetsForcedOffInCloudMode(t *testing.T) {
	setupSyntheticsDB(t)
	previousCloud := config.Config.CloudMode
	previousAllow := config.Config.SyntheticsAllowPrivateTargets
	t.Cleanup(func() {
		config.Config.CloudMode = previousCloud
		config.Config.SyntheticsAllowPrivateTargets = previousAllow
	})

	config.Config.CloudMode = ""
	config.Config.SyntheticsAllowPrivateTargets = ""
	if !AllowPrivateTargets() {
		t.Fatal("self-hosted default must allow private targets")
	}

	// Cloud mode must force the SSRF guard on even when the env var says allow.
	config.Config.CloudMode = "true"
	config.Config.SyntheticsAllowPrivateTargets = "true"
	if AllowPrivateTargets() {
		t.Fatal("cloud mode must never allow private targets")
	}
}

func TestScheduleSkipsBrowserChecksWhenModeOff(t *testing.T) {
	projectId := setupSyntheticsDB(t)
	previousMode := config.Config.SyntheticsBrowserMode
	t.Cleanup(func() { config.Config.SyntheticsBrowserMode = previousMode })

	config.Config.SyntheticsBrowserMode = BrowserModeOff
	now := time.Now().UTC()
	check := createTestCheck(t, projectId, models.CheckTypeBrowser, `{"script":"import {} from '@playwright/test';"}`, 60, 1, now.Add(-time.Minute))

	ScheduleOnce(context.Background(), now)
	if runs := allRuns(t); len(runs) != 0 {
		t.Fatalf("expected no queued runs with browser mode off, got %d", len(runs))
	}
	// The pointer must still advance so the check resumes on schedule (and the
	// scheduler does not refetch it every tick) once the mode comes back.
	reloaded := reloadCheck(t, check.Id)
	if !reloaded.NextRunAt.Equal(now.Add(60 * time.Second)) {
		t.Errorf("next_run_at = %s, want %s", reloaded.NextRunAt, now.Add(60*time.Second))
	}

	config.Config.SyntheticsBrowserMode = BrowserModeRemote
	later := now.Add(2 * time.Minute)
	ScheduleOnce(context.Background(), later)
	if runs := allRuns(t); len(runs) != 1 {
		t.Fatalf("expected 1 queued run with browser mode on, got %d", len(runs))
	}
}

func TestExecuteHttpCheckRecordsUp(t *testing.T) {
	projectId := setupSyntheticsDB(t)
	var syntheticsHeader atomic.Value
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		syntheticsHeader.Store(r.Header.Get("X-Traceway-Synthetics"))
		w.WriteHeader(200)
		fmt.Fprint(w, "hello world")
	}))
	defer server.Close()

	now := time.Now().UTC()
	check := createTestCheck(t, projectId, models.CheckTypeHttp, httpConfig(server.URL, `"assertions":{"bodyContains":"hello"}`), 60, 1, now.Add(-time.Minute))

	ScheduleOnce(context.Background(), now)
	ExecuteOnce(context.Background(), now)

	if got := syntheticsHeader.Load(); got != "1" {
		t.Errorf("X-Traceway-Synthetics = %v, want 1", got)
	}

	if runs := allRuns(t); len(runs) != 0 {
		t.Fatalf("expected run row deleted after execution, got %d rows", len(runs))
	}
	reloaded := reloadCheck(t, check.Id)
	if reloaded.CurrentStatus != models.CheckStatusUp {
		t.Errorf("current_status = %s, want up", reloaded.CurrentStatus)
	}
	if reloaded.ConsecutiveFailures != 0 {
		t.Errorf("consecutive_failures = %d, want 0", reloaded.ConsecutiveFailures)
	}
	if reloaded.LastRunAt == nil {
		t.Error("last_run_at not set")
	}

	results := checkResults(t, projectId, check.Id)
	if len(results) != 1 {
		t.Fatalf("expected 1 telemetry result, got %d", len(results))
	}
	if results[0].Status != models.CheckResultUp || results[0].StatusCode != 200 {
		t.Errorf("unexpected result %+v", results[0])
	}
	if results[0].LatencyMs <= 0 {
		t.Errorf("latency_ms = %f, want > 0", results[0].LatencyMs)
	}
}

func TestFailureThresholdIncidentAndRecovery(t *testing.T) {
	projectId := setupSyntheticsDB(t)
	var failing atomic.Bool
	failing.Store(true)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if failing.Load() {
			w.WriteHeader(500)
			return
		}
		w.WriteHeader(200)
	}))
	defer server.Close()

	transitions := make(chan StateTransition, 4)
	RegisterTransitionWriter(func(_ *sql.Tx, transition StateTransition) (func(), error) {
		transitions <- transition
		return nil, nil
	})

	now := time.Now().UTC()
	check := createTestCheck(t, projectId, models.CheckTypeHttp, httpConfig(server.URL, ""), 60, 2, now.Add(-time.Minute))

	runOnce := func(tick time.Time) {
		ScheduleOnce(context.Background(), tick)
		ExecuteOnce(context.Background(), tick)
	}

	// First failure: below the threshold, no transition.
	runOnce(now)
	reloaded := reloadCheck(t, check.Id)
	if reloaded.CurrentStatus != models.CheckStatusUnknown || reloaded.ConsecutiveFailures != 1 {
		t.Fatalf("after first failure: status=%s failures=%d, want unknown/1", reloaded.CurrentStatus, reloaded.ConsecutiveFailures)
	}
	select {
	case tr := <-transitions:
		t.Fatalf("unexpected transition after first failure: %+v", tr)
	case <-time.After(100 * time.Millisecond):
	}

	// Second failure crosses the threshold: down + incident + notification.
	runOnce(now.Add(61 * time.Second))
	reloaded = reloadCheck(t, check.Id)
	if reloaded.CurrentStatus != models.CheckStatusDown || reloaded.ConsecutiveFailures != 2 {
		t.Fatalf("after second failure: status=%s failures=%d, want down/2", reloaded.CurrentStatus, reloaded.ConsecutiveFailures)
	}
	select {
	case tr := <-transitions:
		if tr.To != models.CheckStatusDown || tr.Check.Id != check.Id {
			t.Fatalf("unexpected transition %+v", tr)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("expected a down transition notification")
	}
	openIncident, err := db.ExecuteTransaction(func(tx *sql.Tx) (*models.CheckIncident, error) {
		return transactional.CheckIncidentRepository.FindOpenByCheck(tx, check.Id)
	})
	if err != nil || openIncident == nil {
		t.Fatalf("expected an open incident, got %+v (%v)", openIncident, err)
	}
	if openIncident.CheckId == nil || *openIncident.CheckId != check.Id {
		t.Fatalf("open incident check id = %v, want %d", openIncident.CheckId, check.Id)
	}
	if openIncident.StatusPageId != nil {
		t.Fatalf("auto incident carries a status page id: %+v", openIncident)
	}
	openUpdates, err := db.ExecuteTransaction(func(tx *sql.Tx) ([]*models.IncidentUpdate, error) {
		return transactional.IncidentUpdateRepository.FindByIncident(tx, openIncident.Id)
	})
	if err != nil {
		t.Fatalf("find incident updates: %v", err)
	}
	if len(openUpdates) != 1 || openUpdates[0].Status != models.IncidentUpdateInvestigating {
		t.Fatalf("expected one seeded investigating update, got %+v", openUpdates)
	}
	if openUpdates[0].Message != "" {
		t.Fatalf("seeded update must not leak the probe error, got %q", openUpdates[0].Message)
	}

	// A third failure must not re-notify or duplicate the incident.
	runOnce(now.Add(122 * time.Second))
	select {
	case tr := <-transitions:
		t.Fatalf("unexpected transition while already down: %+v", tr)
	case <-time.After(100 * time.Millisecond):
	}

	// Recovery: up + incident resolved + notification.
	failing.Store(false)
	runOnce(now.Add(183 * time.Second))
	reloaded = reloadCheck(t, check.Id)
	if reloaded.CurrentStatus != models.CheckStatusUp || reloaded.ConsecutiveFailures != 0 {
		t.Fatalf("after recovery: status=%s failures=%d, want up/0", reloaded.CurrentStatus, reloaded.ConsecutiveFailures)
	}
	select {
	case tr := <-transitions:
		if tr.From != models.CheckStatusDown || tr.To != models.CheckStatusUp {
			t.Fatalf("unexpected recovery transition %+v", tr)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("expected a recovery transition notification")
	}
	stillOpen, err := db.ExecuteTransaction(func(tx *sql.Tx) (*models.CheckIncident, error) {
		return transactional.CheckIncidentRepository.FindOpenByCheck(tx, check.Id)
	})
	if err != nil {
		t.Fatalf("find open incident: %v", err)
	}
	if stillOpen != nil {
		t.Fatalf("incident not resolved: %+v", stillOpen)
	}
	resolvedUpdates, err := db.ExecuteTransaction(func(tx *sql.Tx) ([]*models.IncidentUpdate, error) {
		return transactional.IncidentUpdateRepository.FindByIncident(tx, openIncident.Id)
	})
	if err != nil {
		t.Fatalf("find incident updates after recovery: %v", err)
	}
	if len(resolvedUpdates) != 2 || resolvedUpdates[0].Status != models.IncidentUpdateResolved {
		t.Fatalf("expected a seeded resolved update on top, got %+v", resolvedUpdates)
	}

	results := checkResults(t, projectId, check.Id)
	if len(results) != 4 {
		t.Fatalf("expected 4 telemetry results, got %d", len(results))
	}
}

func TestExpiredQueuedRunRecordedAsMissed(t *testing.T) {
	projectId := setupSyntheticsDB(t)
	now := time.Now().UTC()
	check := createTestCheck(t, projectId, models.CheckTypeHttp, httpConfig("http://example.invalid", ""), 30, 1, now.Add(time.Hour))

	if _, err := db.ExecuteTransaction(func(tx *sql.Tx) (int, error) {
		return transactional.CheckRunRepository.Enqueue(tx, &models.CheckRun{
			CheckId:      check.Id,
			ProjectId:    projectId,
			CheckType:    check.CheckType,
			Status:       models.CheckRunQueued,
			ScheduledFor: now.Add(-10 * time.Minute),
			ExpiresAt:    now.Add(-9 * time.Minute),
			CreatedAt:    now.Add(-10 * time.Minute),
		})
	}); err != nil {
		t.Fatalf("enqueue stale run: %v", err)
	}

	ScheduleOnce(context.Background(), now)

	if runs := allRuns(t); len(runs) != 0 {
		t.Fatalf("expected expired run deleted, got %d rows", len(runs))
	}
	results := checkResults(t, projectId, check.Id)
	if len(results) != 1 || results[0].Status != models.CheckResultMissed {
		t.Fatalf("expected 1 missed result, got %+v", results)
	}
	// A missed probe is no evidence of health: state must be untouched.
	if reloaded := reloadCheck(t, check.Id); reloaded.CurrentStatus != models.CheckStatusUnknown {
		t.Errorf("current_status = %s, want unknown", reloaded.CurrentStatus)
	}
}

func TestStaleClaimedRunIsReclaimed(t *testing.T) {
	projectId := setupSyntheticsDB(t)
	now := time.Now().UTC()
	check := createTestCheck(t, projectId, models.CheckTypeHttp, httpConfig("http://example.invalid", ""), 600, 1, now.Add(time.Hour))

	runId, err := db.ExecuteTransaction(func(tx *sql.Tx) (int, error) {
		id, err := transactional.CheckRunRepository.Enqueue(tx, &models.CheckRun{
			CheckId:      check.Id,
			ProjectId:    projectId,
			CheckType:    check.CheckType,
			Status:       models.CheckRunQueued,
			ScheduledFor: now.Add(-time.Minute),
			ExpiresAt:    now.Add(4 * time.Minute),
			CreatedAt:    now.Add(-time.Minute),
		})
		if err != nil {
			return 0, err
		}
		// Claimed 10 minutes ago by an executor that died.
		if _, err := transactional.CheckRunRepository.Claim(tx, id, "dead-instance", now.Add(-10*time.Minute)); err != nil {
			return 0, err
		}
		return id, nil
	})
	if err != nil {
		t.Fatalf("enqueue+claim: %v", err)
	}

	ScheduleOnce(context.Background(), now)

	runs := allRuns(t)
	if len(runs) != 1 || runs[0].Id != runId {
		t.Fatalf("expected the run to survive, got %+v", runs)
	}
	if runs[0].Status != models.CheckRunQueued || runs[0].ClaimedAt != nil {
		t.Fatalf("expected the stale claim reclaimed to queued, got %+v", runs[0])
	}
}

// A deploy stops the process while its probes are in flight. Their runs stayed
// claimed by the dead process until the stale-claim reclaim, which only finds
// them expired and records them missed. Stop must hand them to the next
// instance instead, and leave the claims of remote runners alone.
func TestStopHandsInFlightRunsToTheNextInstance(t *testing.T) {
	projectId := setupSyntheticsDB(t)
	old, next := newLocalExecutor(), newLocalExecutor()
	types := [3]string{models.CheckTypeHttp}
	var probes atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		probes.Add(1)
		w.WriteHeader(200)
	}))
	defer server.Close()

	now := time.Now().UTC()
	check := createTestCheck(t, projectId, models.CheckTypeHttp, httpConfig(server.URL, ""), 60, 1, now.Add(-time.Minute))
	browser := createTestCheck(t, projectId, models.CheckTypeBrowser, `{"script":"import {} from '@playwright/test';"}`, 60, 1, now.Add(time.Hour))

	ScheduleOnce(context.Background(), now)
	runs := allRuns(t)
	if len(runs) != 1 {
		t.Fatalf("expected 1 queued run, got %d", len(runs))
	}
	inFlightId := runs[0].Id
	claimed, _, err := old.claimBatch(t.Context(), now, types)
	if err != nil || len(claimed) != 1 {
		t.Fatalf("local claim = %v, %v", claimed, err)
	}
	old.batches.Done()
	remoteId, err := db.ExecuteTransaction(func(tx *sql.Tx) (int, error) {
		id, err := transactional.CheckRunRepository.Enqueue(tx, &models.CheckRun{
			CheckId: browser.Id, ProjectId: projectId, CheckType: browser.CheckType, Status: models.CheckRunQueued,
			ScheduledFor: now, ExpiresAt: now.Add(time.Minute), CreatedAt: now,
		})
		if err != nil {
			return 0, err
		}
		_, err = transactional.CheckRunRepository.Claim(tx, id, "remote-runner", now)
		return id, err
	})
	if err != nil {
		t.Fatalf("claim runs: %v", err)
	}

	old.stop(context.Background())

	runs = allRuns(t)
	if len(runs) != 2 {
		t.Fatalf("after handoff got %d runs, want local and remote", len(runs))
	}
	for _, run := range runs {
		switch run.Id {
		case inFlightId:
			if run.Status != models.CheckRunQueued || run.ClaimedBy != old.owner || run.ClaimedAt != nil {
				t.Errorf("in-flight run after Stop = %s by %q, want queued with finishing owner", run.Status, run.ClaimedBy)
			}
		case remoteId:
			if run.Status != models.CheckRunClaimed || run.ClaimedBy != "remote-runner" {
				t.Errorf("remote runner's run after Stop = %s by %q, want still claimed by remote-runner", run.Status, run.ClaimedBy)
			}
		}
	}

	// The stopping instance claims nothing more.
	old.executeBatch(context.Background(), now.Add(time.Second), types, 1)
	if got := probes.Load(); got != 0 {
		t.Errorf("a stopped instance probed %d times, want 0", got)
	}

	// The next instance starts before the run expires and executes it; the
	// tick five minutes later is where the deploy's runs were recorded missed.
	next.executeBatch(context.Background(), now.Add(10*time.Second), types, 1)
	ScheduleOnce(context.Background(), now.Add(staleClaimAge+time.Minute))

	results := checkResults(t, projectId, check.Id)
	statuses := make([]string, 0, len(results))
	for _, result := range results {
		statuses = append(statuses, result.Status)
	}
	if len(results) != 1 || results[0].Status != models.CheckResultUp {
		t.Fatalf("results of the run in flight during the deploy = %v, want [up]", statuses)
	}
}

func TestProcessOutcomeDiscardsLostClaim(t *testing.T) {
	projectId := setupSyntheticsDB(t)
	now := time.Now().UTC()
	check := createTestCheck(t, projectId, models.CheckTypeHttp, httpConfig("http://example.invalid", ""), 60, 1, now.Add(time.Hour))

	run := &models.CheckRun{
		CheckId:      check.Id,
		ProjectId:    projectId,
		CheckType:    check.CheckType,
		Status:       models.CheckRunQueued,
		ScheduledFor: now,
		ExpiresAt:    now.Add(time.Minute),
		CreatedAt:    now,
	}
	if _, err := db.ExecuteTransaction(func(tx *sql.Tx) (int, error) {
		id, err := transactional.CheckRunRepository.Enqueue(tx, run)
		run.Id = id
		if err != nil {
			return 0, err
		}
		_, err = transactional.CheckRunRepository.Claim(tx, id, "owner-a", now)
		return id, err
	}); err != nil {
		t.Fatalf("enqueue+claim: %v", err)
	}

	dir := t.TempDir()
	store, err := storage.NewLocalStorage(dir)
	if err != nil {
		t.Fatal(err)
	}
	prev := storage.Store
	storage.Store = historyCheckingStore{Storage: store, beforeWrite: func(ctx context.Context) {
		if _, ok := ctx.Deadline(); !ok || ctx.Err() != nil {
			t.Fatal("missing live artifact deadline")
		}
		if rows := checkResults(t, projectId, check.Id); len(rows) != 1 {
			t.Fatalf("artifact write before history: %d rows", len(rows))
		}
	}}
	t.Cleanup(func() { storage.Store = prev })
	outcome := Outcome{Status: models.CheckResultDown, ErrorMsg: "boom", ExecutedAt: now, TlsDaysRemaining: -1,
		screenshot: []byte("screenshot"), output: "output"}
	if won, err := ProcessOutcome(t.Context(), run, "owner-b", outcome); err != nil || won {
		t.Fatalf("losing finalize = %v, %v", won, err)
	}
	if entries, err := os.ReadDir(dir); err != nil || len(entries) != 0 {
		t.Fatalf("losing attempt left artifacts: %v, %v", entries, err)
	}

	if reloaded := reloadCheck(t, check.Id); reloaded.CurrentStatus != models.CheckStatusUnknown || reloaded.ConsecutiveFailures != 0 {
		t.Fatalf("lost claim must not change state, got %+v", reloaded)
	}
	if results := checkResults(t, projectId, check.Id); len(results) != 0 {
		t.Fatalf("lost claim must not record telemetry, got %d rows", len(results))
	}
	if runs := allRuns(t); len(runs) != 1 {
		t.Fatalf("run row must survive a lost finalize, got %d", len(runs))
	}
	ended, cancel := context.WithCancel(t.Context())
	cancel()
	if won, err := ProcessOutcome(ended, run, "owner-a", outcome); err != nil || !won {
		t.Fatalf("winning finalize = %v, %v", won, err)
	}
	rows := checkResults(t, projectId, check.Id)
	if len(rows) != 1 {
		t.Fatalf("winning results = %d, want 1", len(rows))
	}
	for _, artifact := range []struct{ key, want string }{{rows[0].ScreenshotKey, "screenshot"}, {rows[0].OutputKey, "output"}} {
		if got, err := store.Read(t.Context(), artifact.key); err != nil || string(got) != artifact.want {
			t.Fatalf("stored artifact = %q, %v; want %q", got, err, artifact.want)
		}
	}
}

// The writer fails only when the main DB cannot store the run. Nothing of the
// run may commit then, and the claim must stay so the retry decides again.
func TestProcessOutcomeKeepsTheClaimWhenAlertsCannotBeStored(t *testing.T) {
	projectId := setupSyntheticsDB(t)
	now := time.Now().UTC()
	check := createTestCheck(t, projectId, models.CheckTypeHttp, httpConfig("http://example.invalid", ""), 60, 1, now.Add(time.Hour))
	run := &models.CheckRun{CheckId: check.Id, ProjectId: projectId, CheckType: check.CheckType, Status: models.CheckRunQueued, ScheduledFor: now, ExpiresAt: now.Add(time.Minute), CreatedAt: now}
	if _, err := db.ExecuteTransaction(func(tx *sql.Tx) (int, error) {
		id, err := transactional.CheckRunRepository.Enqueue(tx, run)
		run.Id = id
		if err != nil {
			return 0, err
		}
		_, err = transactional.CheckRunRepository.Claim(tx, id, "owner", now)
		return id, err
	}); err != nil {
		t.Fatalf("enqueue+claim: %v", err)
	}
	storeFails := true
	RegisterTransitionWriter(func(*sql.Tx, StateTransition) (func(), error) {
		if storeFails {
			return nil, fmt.Errorf("main DB unavailable")
		}
		return nil, nil
	})
	outcome := Outcome{Status: models.CheckResultDown, ErrorMsg: "boom", ExecutedAt: now, ExecutedBy: "owner", TlsDaysRemaining: -1}

	if ok, err := ProcessOutcome(context.Background(), run, "owner", outcome); err == nil || ok {
		t.Fatalf("ProcessOutcome = %v, %v; want an error", ok, err)
	}
	if reloaded := reloadCheck(t, check.Id); reloaded.CurrentStatus != models.CheckStatusUnknown {
		t.Fatalf("status = %s, want the transition rolled back", reloaded.CurrentStatus)
	}
	if runs := allRuns(t); len(runs) != 1 {
		t.Fatalf("claim must survive for the retry, %d runs left", len(runs))
	}
	if results := checkResults(t, projectId, check.Id); len(results) != 0 {
		t.Fatalf("probe history rows = %d, want none before the run is stored", len(results))
	}

	storeFails = false
	if ok, err := ProcessOutcome(context.Background(), run, "owner", outcome); err != nil || !ok {
		t.Fatalf("retry = %v, %v", ok, err)
	}
	if reloaded := reloadCheck(t, check.Id); reloaded.CurrentStatus != models.CheckStatusDown {
		t.Fatalf("status after retry = %s, want down", reloaded.CurrentStatus)
	}
}

func TestTcpCheckUpAndDown(t *testing.T) {
	projectId := setupSyntheticsDB(t)
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen: %v", err)
	}
	defer listener.Close()
	go func() {
		for {
			conn, err := listener.Accept()
			if err != nil {
				return
			}
			fmt.Fprint(conn, "WELCOME traceway\n")
			conn.Close()
		}
	}()

	port := listener.Addr().(*net.TCPAddr).Port
	now := time.Now().UTC()
	upCheck := createTestCheck(t, projectId, models.CheckTypeTcp,
		fmt.Sprintf(`{"host":"127.0.0.1","port":%d,"expectContains":"WELCOME"}`, port), 60, 1, now.Add(-time.Minute))

	closedPort := port + 1
	downCheck := createTestCheck(t, projectId, models.CheckTypeTcp,
		fmt.Sprintf(`{"host":"127.0.0.1","port":%d}`, closedPort), 60, 1, now.Add(-time.Minute))

	ScheduleOnce(context.Background(), now)
	ExecuteOnce(context.Background(), now)

	if reloaded := reloadCheck(t, upCheck.Id); reloaded.CurrentStatus != models.CheckStatusUp {
		t.Errorf("tcp up check status = %s, want up", reloaded.CurrentStatus)
	}
	if reloaded := reloadCheck(t, downCheck.Id); reloaded.CurrentStatus != models.CheckStatusDown {
		t.Errorf("tcp down check status = %s, want down", reloaded.CurrentStatus)
	}
}

func TestStopDrainsRunningProbeAndHandsOffWaitingProbe(t *testing.T) {
	project := setupSyntheticsDB(t)
	old, next := newLocalExecutor(), newLocalExecutor()
	types := [3]string{models.CheckTypeHttp}
	started := make(chan struct{})
	finish := make(chan struct{})
	var requests atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		if requests.Add(1) == 1 {
			close(started)
			<-finish
		}
	}))
	defer server.Close()
	unblock := sync.OnceFunc(func() { close(finish) })
	defer unblock()
	deadline, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()
	now := time.Now().UTC()
	checks := []*models.SyntheticCheck{
		createTestCheck(t, project, models.CheckTypeHttp, httpConfig(server.URL, ""), 30, 1, now),
		createTestCheck(t, project, models.CheckTypeHttp, httpConfig(server.URL, ""), 30, 1, now),
	}
	ScheduleOnce(t.Context(), now)
	batchDone := make(chan struct{})
	go func() { defer close(batchDone); old.executeBatch(t.Context(), now, types, 1) }()
	select {
	case <-started:
	case <-batchDone:
		t.Fatal("batch ended without sending a probe")
	case <-deadline.Done():
		t.Fatal("first probe never arrived")
	}
	stopped := make(chan struct{})
	go func() { defer close(stopped); old.stop(t.Context()) }()
	select {
	case <-old.claimCtx.Done():
	case <-deadline.Done():
		t.Fatal("shutdown never started")
	}
	unblock()
	select {
	case <-stopped:
	case <-deadline.Done():
		t.Fatal("shutdown did not finish")
	}
	select {
	case <-batchDone:
	case <-deadline.Done():
		t.Fatal("batch did not finish")
	}
	if got := requests.Load(); got != 1 {
		t.Fatalf("departing executor sent %d probes, want 1", got)
	}
	next.executeBatch(t.Context(), now.Add(time.Second), types, 1)
	for _, check := range checks {
		rows := checkResults(t, project, check.Id)
		if len(rows) != 1 || rows[0].Status != models.CheckResultUp {
			t.Fatalf("check %d results = %+v", check.Id, rows)
		}
	}
	if got := requests.Load(); got != 2 {
		t.Fatalf("two monitors received %d probes", got)
	}
}

func TestHandoffFinalization(t *testing.T) {
	for _, scenario := range []string{"still queued", "reclaimed", "already expired", "paused then resumed", "paused after release"} {
		t.Run(scenario, func(t *testing.T) {
			project := setupSyntheticsDB(t)
			old, next := newLocalExecutor(), newLocalExecutor()
			types := [3]string{models.CheckTypeHttp}
			now := time.Now().UTC()
			if scenario == "already expired" {
				now = now.Add(-time.Minute)
			}
			check := createTestCheck(t, project, models.CheckTypeHttp, httpConfig("http://example.invalid", ""), 30, 1, now)
			ScheduleOnce(t.Context(), now)
			claimed, _, err := old.claimBatch(t.Context(), now, types)
			if err != nil || len(claimed) != 1 {
				t.Fatalf("claim = %v, %v", claimed, err)
			}
			if scenario == "paused then resumed" {
				_, err := db.ExecuteTransaction(func(tx *sql.Tx) (struct{}, error) {
					return struct{}{}, transactional.CheckRunRepository.PauseCheck(tx, check.Id)
				})
				if err != nil {
					t.Fatal(err)
				}
			}
			// A batch whose probe outlives the drain window.
			ctx, cancel := context.WithTimeout(t.Context(), 500*time.Millisecond)
			defer cancel()
			old.stop(ctx)
			defer old.batches.Done()
			run := claimed[0].run
			if scenario == "paused after release" {
				_, err := db.ExecuteTransaction(func(tx *sql.Tx) (struct{}, error) {
					return struct{}{}, transactional.CheckRunRepository.PauseCheck(tx, check.Id)
				})
				if err != nil {
					t.Fatal(err)
				}
			}
			switch scenario {
			case "already expired", "paused then resumed", "paused after release":
				rows := allRuns(t)
				if len(rows) != 1 || rows[0].Status != models.CheckRunClaimed {
					t.Fatal("unexecutable run was requeued")
				}
			case "reclaimed":
				items, _, err := next.claimBatch(t.Context(), now, types)
				if err != nil || len(items) != 1 {
					t.Fatalf("replacement claim = %v, %v", items, err)
				}
				defer next.batches.Done()
			case "still queued":
				rows := allRuns(t)
				if len(rows) != 1 || rows[0].Status != models.CheckRunQueued {
					t.Fatal("unfinished run was not handed off")
				}
			}
			won, err := ProcessOutcome(t.Context(), run, old.owner, Outcome{Status: models.CheckResultUp, ExecutedAt: now})
			if err != nil || won != (scenario != "reclaimed") {
				t.Fatalf("old executor finalized = %v, err = %v", won, err)
			}
		})
	}
}

func TestStopDuringClaimAndReleaseDeadline(t *testing.T) {
	project := setupSyntheticsDB(t)
	old := newLocalExecutor()
	now := time.Now().UTC()
	types := [3]string{models.CheckTypeHttp}
	createTestCheck(t, project, models.CheckTypeHttp, httpConfig("http://example.invalid", ""), 30, 1, now)
	ScheduleOnce(t.Context(), now)
	items, _, err := old.claimBatch(t.Context(), now, types)
	if err != nil || len(items) != 1 {
		t.Fatalf("first claim = %v, %v", items, err)
	}
	old.batches.Done()
	conn, err := db.DB.Conn(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	waits := db.DB.Stats().WaitCount
	claimDone := make(chan struct{})
	go func() { defer close(claimDone); old.executeBatch(t.Context(), now, types, 1) }()
	limit := time.Now().Add(5 * time.Second)
	for db.DB.Stats().WaitCount == waits {
		if time.Now().After(limit) {
			t.Fatal("claim never waited for the database connection")
		}
		time.Sleep(time.Millisecond)
	}
	ctx, cancel := context.WithTimeout(t.Context(), 100*time.Millisecond)
	defer cancel()
	old.stop(ctx)
	select {
	case <-claimDone:
	case <-time.After(time.Second):
		t.Fatal("unfinished claim survived shutdown")
	}
	if ctx.Err() != context.DeadlineExceeded {
		t.Fatal("release did not honor its database deadline")
	}
	conn.Close()
	if runs := allRuns(t); len(runs) != 1 || runs[0].Status != models.CheckRunClaimed {
		t.Fatalf("timed-out release changed runs: %v", runs)
	}
	old.stop(t.Context())
	if runs := allRuns(t); len(runs) != 1 || runs[0].Status != models.CheckRunQueued {
		t.Fatalf("retry failed to hand off: %v", runs)
	}
}

func TestExecutorChecksQueueAtStartup(t *testing.T) {
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	started := make(chan struct{})
	go executorLoop(ctx, nil, func(time.Time) { close(started); cancel() })
	select {
	case <-started:
	case <-time.After(time.Second):
		t.Fatal("startup waited for the polling interval")
	}
}

type historyCheckingStore struct {
	storage.Storage
	beforeWrite func(context.Context)
}

func (s historyCheckingStore) Write(ctx context.Context, key string, data []byte) error {
	s.beforeWrite(ctx)
	return s.Storage.Write(ctx, key, data)
}

func TestShutdownDoesNotReplayDispatchedPost(t *testing.T) {
	project := setupSyntheticsDB(t)
	old, next := newLocalExecutor(), newLocalExecutor()
	types := [3]string{models.CheckTypeHttp}
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()
	started := make(chan struct{})
	finish := make(chan struct{})
	unblock := sync.OnceFunc(func() { close(finish) })
	var hits atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(_ http.ResponseWriter, req *http.Request) {
		if req.Method != http.MethodPost {
			t.Errorf("method = %s", req.Method)
		}
		if hits.Add(1) == 1 {
			close(started)
			<-finish
		}
	}))
	defer server.Close()
	defer unblock()
	now := time.Now().UTC()
	check := createTestCheck(t, project, models.CheckTypeHttp, fmt.Sprintf(`{"url":%q,"method":"POST"}`, server.URL), 60, 1, now)
	ScheduleOnce(ctx, now)
	done := make(chan struct{})
	go func() { defer close(done); old.executeBatch(ctx, now, types, 1) }()
	select {
	case <-started:
	case <-done:
		t.Fatal("batch ended without sending POST")
	case <-ctx.Done():
		t.Fatal("POST did not start")
	}
	drain, stop := context.WithTimeout(ctx, 250*time.Millisecond)
	defer stop()
	old.stop(drain)
	next.executeBatch(ctx, now.Add(time.Second), types, 1)
	unblock()
	select {
	case <-done:
	case <-ctx.Done():
		t.Fatal("POST did not finish")
	}
	rows := checkResults(t, project, check.Id)
	if hits.Load() != 1 || len(rows) != 1 || rows[0].Status != models.CheckResultUp {
		t.Fatalf("POST requests = %d, results = %+v", hits.Load(), rows)
	}
}
