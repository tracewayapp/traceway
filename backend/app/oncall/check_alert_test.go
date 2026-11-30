//go:build !transactional_pg && !telemetry_ch && !telemetry_duckdb

package oncall

import (
	"database/sql"
	"fmt"
	"testing"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/notifications"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
	"github.com/tracewayapp/traceway/backend/v2/app/synthetics"
)

func seedCheckDownEscalationRule(t *testing.T, fixture *escalatorFixture) int {
	t.Helper()
	notifications.RegisterRulePager(ApplyRulePage, Wake)

	policyId := createPolicy(t, fixture.OrgId, `{"schemaVersion":1,"steps":[{"targets":[{"type":"user","id":`+fmt.Sprintf("%d", fixture.Alice)+`}],"delayMinutes":5}]}`)

	ruleId, err := db.ExecuteTransaction(func(tx *sql.Tx) (int, error) {
		now := time.Now().UTC()
		channel := &models.NotificationChannel{
			ProjectId:   fixture.ProjectId,
			Name:        "Escalation",
			ChannelType: "escalation",
			Config:      []byte(fmt.Sprintf(`{"policyId":%d}`, policyId)),
			Enabled:     true,
			CreatedAt:   now,
			UpdatedAt:   now,
		}
		channelId, err := transactional.NotificationChannelRepository.Create(tx, channel)
		if err != nil {
			return 0, err
		}
		return transactional.NotificationRuleRepository.Create(tx, &models.NotificationRule{
			ProjectId:       fixture.ProjectId,
			ChannelId:       channelId,
			Name:            "Checks down",
			RuleType:        "check_down",
			Config:          []byte(`{}`),
			Enabled:         true,
			CooldownMinutes: 15,
			CreatedAt:       now,
			UpdatedAt:       now,
		})
	})
	if err != nil {
		t.Fatalf("seed rule: %v", err)
	}
	t.Cleanup(func() { notifications.ClearRuleState(ruleId) })
	return ruleId
}

func checkWent(check models.SyntheticCheck, from, to string) synthetics.StateTransition {
	return synthetics.StateTransition{Check: check, From: from, To: to, ErrorMsg: "status code 503", At: time.Now().UTC()}
}

// persistTransition schedules a transition the way synthetics.ProcessOutcome
// does: inside a transaction, then the post-commit work.
func persistTransition(t *testing.T, transition synthetics.StateTransition) {
	t.Helper()
	afterCommit, err := db.ExecuteTransaction(func(tx *sql.Tx) (func(), error) {
		return notifications.PersistCheckStateChange(tx, transition)
	})
	if err != nil {
		t.Fatalf("persist transition: %v", err)
	}
	afterCommit()
}

// TestCheckDownOpensPageAndRecoveryAutoResolves exercises the full synthetic
// check alerting loop through an escalation channel: down opens a page,
// recovery resolves it with no resolving user.
func TestCheckDownOpensPageAndRecoveryAutoResolves(t *testing.T) {
	fixture := setupEscalatorDB(t)
	ruleId := seedCheckDownEscalationRule(t, fixture)

	check := models.SyntheticCheck{
		Id:                  7,
		ProjectId:           fixture.ProjectId,
		Name:                "API health",
		CheckType:           models.CheckTypeHttp,
		ConsecutiveFailures: 2,
	}

	// Down transition opens a page under the rule-scoped dedup key.
	persistTransition(t, checkWent(check, models.CheckStatusUp, models.CheckStatusDown))

	dedupKey := fmt.Sprintf("%d|check:%d", ruleId, check.Id)
	page := findPageByDedupKey(t, dedupKey)
	if page == nil {
		t.Fatal("expected the down transition to open a page")
	}
	if page.Status != models.PageStatusOpen || page.RuleType != "check_down" {
		t.Fatalf("unexpected page %+v", page)
	}

	// Recovery must resolve the page (system resolve), never open another.
	persistTransition(t, checkWent(check, models.CheckStatusDown, models.CheckStatusUp))

	if open := findPageByDedupKey(t, dedupKey); open != nil {
		t.Fatalf("expected the page resolved after recovery, still open: %+v", open)
	}
	resolved := reloadPage(t, page.Id)
	if resolved.Status != models.PageStatusResolved {
		t.Fatalf("page status = %s, want resolved", resolved.Status)
	}
	if resolved.ResolvedBy != nil {
		t.Fatalf("system resolve must leave resolved_by NULL, got %v", *resolved.ResolvedBy)
	}
}

// Issue #387: an outage that began inside the rule's cooldown opened no page,
// and nothing fired again for as long as it lasted.
func TestSecondOutageInsideCooldownOpensNewPage(t *testing.T) {
	fixture := setupEscalatorDB(t)
	ruleId := seedCheckDownEscalationRule(t, fixture)
	check := models.SyntheticCheck{Id: 8, ProjectId: fixture.ProjectId, Name: "API health", CheckType: models.CheckTypeHttp, ConsecutiveFailures: 1}
	dedupKey := fmt.Sprintf("%d|check:%d", ruleId, check.Id)

	persistTransition(t, checkWent(check, models.CheckStatusUp, models.CheckStatusDown))
	first := findPageByDedupKey(t, dedupKey)
	if first == nil {
		t.Fatal("expected the first outage to open a page")
	}
	persistTransition(t, checkWent(check, models.CheckStatusDown, models.CheckStatusUp))

	persistTransition(t, checkWent(check, models.CheckStatusUp, models.CheckStatusDown))
	second := findPageByDedupKey(t, dedupKey)
	if second == nil {
		t.Fatal("expected the second outage to open a page")
	}
	if second.Id == first.Id {
		t.Fatalf("the second outage reused page %d instead of opening a new one", first.Id)
	}
}

// Issue #391: a snooze muted the recovery along with the alerts, so the page
// an outage had already opened stayed open after the monitor came back.
func TestRecoveryResolvesPageWhileRuleSnoozed(t *testing.T) {
	fixture := setupEscalatorDB(t)
	ruleId := seedCheckDownEscalationRule(t, fixture)
	check := models.SyntheticCheck{Id: 9, ProjectId: fixture.ProjectId, Name: "API health", CheckType: models.CheckTypeHttp, ConsecutiveFailures: 1}
	dedupKey := fmt.Sprintf("%d|check:%d", ruleId, check.Id)

	persistTransition(t, checkWent(check, models.CheckStatusUp, models.CheckStatusDown))
	page := findPageByDedupKey(t, dedupKey)
	if page == nil {
		t.Fatal("expected the down transition to open a page")
	}

	_, err := db.ExecuteTransaction(func(tx *sql.Tx) (struct{}, error) {
		until := time.Now().UTC().Add(time.Hour)
		return struct{}{}, transactional.NotificationRuleRepository.UpdateSnoozedUntil(tx, ruleId, &until)
	})
	if err != nil {
		t.Fatalf("snooze rule: %v", err)
	}

	persistTransition(t, checkWent(check, models.CheckStatusDown, models.CheckStatusUp))

	if status := reloadPage(t, page.Id).Status; status != models.PageStatusResolved {
		t.Fatalf("page status = %s, want resolved", status)
	}
}

// seedClaimedMonitor creates an up monitor with one claimed run and an email
// check_down rule next to whatever rules the test seeded.
func seedClaimedMonitor(t *testing.T, fixture *escalatorFixture) (*models.SyntheticCheck, *models.CheckRun) {
	t.Helper()
	now := time.Now().UTC()
	check := &models.SyntheticCheck{ProjectId: fixture.ProjectId, Name: "probe", CheckType: models.CheckTypeHttp, Enabled: true, Config: []byte("{}"), FailureThreshold: 1, CurrentStatus: models.CheckStatusUp, CreatedAt: now, UpdatedAt: now, NextRunAt: now}
	run := &models.CheckRun{ProjectId: fixture.ProjectId, CheckType: check.CheckType, Status: models.CheckRunClaimed, ClaimedBy: "runner", ClaimedAt: &now, ScheduledFor: now, CreatedAt: now, ExpiresAt: now.Add(time.Minute)}
	_, err := db.ExecuteTransaction(func(tx *sql.Tx) (int, error) {
		id, err := transactional.SyntheticCheckRepository.Create(tx, check)
		if err != nil {
			return 0, err
		}
		check.Id = id
		run.CheckId = id
		run.Id, err = transactional.CheckRunRepository.Enqueue(tx, run)
		if err != nil {
			return 0, err
		}
		channelID, err := transactional.NotificationChannelRepository.Create(tx, &models.NotificationChannel{ProjectId: fixture.ProjectId, Name: "Email", ChannelType: "email", Config: []byte("{}"), Enabled: true, CreatedAt: now, UpdatedAt: now})
		if err != nil {
			return 0, err
		}
		return transactional.NotificationRuleRepository.Create(tx, &models.NotificationRule{ProjectId: fixture.ProjectId, ChannelId: channelID, Name: "Monitor email", RuleType: "check_down", Config: []byte("{}"), Enabled: true, CreatedAt: now, UpdatedAt: now})
	})
	if err != nil {
		t.Fatal(err)
	}
	return check, run
}

type monitorState struct {
	status                       string
	openIncidents, pages, outbox int
	claims                       int
}

func loadMonitorState(t *testing.T, checkId, runId int) monitorState {
	t.Helper()
	var s monitorState
	err := db.DB.QueryRow(`SELECT current_status,
		(SELECT COUNT(*) FROM check_incidents WHERE check_id = ? AND resolved_at IS NULL),
		(SELECT COUNT(*) FROM pages WHERE status <> 'resolved'),
		(SELECT COUNT(*) FROM notification_outbox WHERE kind = 'rule'),
		(SELECT COUNT(*) FROM check_runs WHERE id = ?)
		FROM synthetic_checks WHERE id = ?`, checkId, runId, checkId).Scan(&s.status, &s.openIncidents, &s.pages, &s.outbox, &s.claims)
	if err != nil {
		t.Fatal(err)
	}
	return s
}

// Losing the process after commit also loses every wakeup. The page and the
// ordinary channel delivery must already exist, and a replay must be a no-op.
func TestMonitorAlertsCommitWithTheTransition(t *testing.T) {
	fixture := setupEscalatorDB(t)
	ruleID := seedCheckDownEscalationRule(t, fixture)
	check, run := seedClaimedMonitor(t, fixture)
	synthetics.RegisterTransitionWriter(func(tx *sql.Tx, tr synthetics.StateTransition) (func(), error) {
		_, err := notifications.PersistCheckStateChange(tx, tr)
		return nil, err
	})
	t.Cleanup(func() { synthetics.RegisterTransitionWriter(nil) })
	now := time.Now().UTC()
	outcome := synthetics.Outcome{Status: models.CheckResultDown, ExecutedAt: now, ExecutedBy: "runner"}

	if ok, err := synthetics.ProcessOutcome(t.Context(), run, "runner", outcome); err != nil || !ok {
		t.Fatalf("down: %v, %v", ok, err)
	}
	want := monitorState{status: models.CheckStatusDown, openIncidents: 1, pages: 1, outbox: 1}
	if got := loadMonitorState(t, check.Id, run.Id); got != want {
		t.Fatalf("after down: %+v, want %+v", got, want)
	}
	if ok, err := synthetics.ProcessOutcome(t.Context(), run, "runner", outcome); err != nil || ok {
		t.Fatalf("replay: %v, %v", ok, err)
	}
	if got := loadMonitorState(t, check.Id, run.Id); got != want {
		t.Fatalf("after replay: %+v, want %+v", got, want)
	}

	var err error
	run.Id, err = db.ExecuteTransaction(func(tx *sql.Tx) (int, error) { return transactional.CheckRunRepository.Enqueue(tx, run) })
	if err != nil {
		t.Fatal(err)
	}
	outcome.Status = models.CheckResultUp
	if ok, err := synthetics.ProcessOutcome(t.Context(), run, "runner", outcome); err != nil || !ok {
		t.Fatalf("recovery: %v, %v", ok, err)
	}
	if got, want := loadMonitorState(t, check.Id, run.Id), (monitorState{status: models.CheckStatusUp, outbox: 2}); got != want {
		t.Fatalf("after recovery: %+v, want %+v", got, want)
	}
	if page := findPageByDedupKey(t, fmt.Sprintf("%d|check:%d", ruleID, check.Id)); page != nil {
		t.Fatal("recovery left an open page")
	}
}

// A channel that cannot take the alert must never keep the monitor from
// recording its outage: the incident, the status and the other rules' alerts
// commit, and the broken rule shows up as a failed notification.
func TestMonitorTransitionCommitsWhenAnAlertCannotBeScheduled(t *testing.T) {
	fixture := setupEscalatorDB(t)
	notifications.RegisterRulePager(ApplyRulePage, Wake)
	brokenRule, err := db.ExecuteTransaction(func(tx *sql.Tx) (int, error) {
		now := time.Now().UTC()
		channelID, err := transactional.NotificationChannelRepository.Create(tx, &models.NotificationChannel{ProjectId: fixture.ProjectId, Name: "Gone", ChannelType: "escalation", Config: []byte(`{"policyId":999999}`), Enabled: true, CreatedAt: now, UpdatedAt: now})
		if err != nil {
			return 0, err
		}
		return transactional.NotificationRuleRepository.Create(tx, &models.NotificationRule{ProjectId: fixture.ProjectId, ChannelId: channelID, Name: "Page on-call", RuleType: "check_down", Config: []byte("{}"), Enabled: true, CreatedAt: now, UpdatedAt: now})
	})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { notifications.ClearRuleState(brokenRule) })
	check, run := seedClaimedMonitor(t, fixture)
	synthetics.RegisterTransitionWriter(notifications.PersistCheckStateChange)
	t.Cleanup(func() { synthetics.RegisterTransitionWriter(nil) })

	outcome := synthetics.Outcome{Status: models.CheckResultDown, ErrorMsg: "status code 503", ExecutedAt: time.Now().UTC(), ExecutedBy: "runner"}
	if ok, err := synthetics.ProcessOutcome(t.Context(), run, "runner", outcome); err != nil || !ok {
		t.Fatalf("down: %v, %v", ok, err)
	}
	want := monitorState{status: models.CheckStatusDown, openIncidents: 1, outbox: 1}
	if got := loadMonitorState(t, check.Id, run.Id); got != want {
		t.Fatalf("after down: %+v, want %+v", got, want)
	}
	rows, _, err := telemetry.FiredNotificationRepository.FindByProject(t.Context(), fixture.ProjectId, 1, 10, "", nil, nil)
	if err != nil {
		t.Fatal(err)
	}
	if len(rows) != 1 || rows[0].RuleId != brokenRule || rows[0].Status != "failed" {
		t.Fatalf("history = %+v, want one failed row for rule %d", rows, brokenRule)
	}
}
