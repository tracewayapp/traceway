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
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
	"github.com/tracewayapp/traceway/backend/v2/app/synthetics"
)

func seedCheckDownEscalationRule(t *testing.T, fixture *escalatorFixture) int {
	t.Helper()
	notifications.RegisterPageOpener(OpenPageFromDispatch)
	notifications.RegisterPageResolver(AutoResolveByDedupKey)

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
	notifications.OnCheckStateChange(checkWent(check, models.CheckStatusUp, models.CheckStatusDown))

	dedupKey := fmt.Sprintf("%d|check:%d", ruleId, check.Id)
	page := findPageByDedupKey(t, dedupKey)
	if page == nil {
		t.Fatal("expected the down transition to open a page")
	}
	if page.Status != models.PageStatusOpen || page.RuleType != "check_down" {
		t.Fatalf("unexpected page %+v", page)
	}

	// Recovery must resolve the page (system resolve), never open another.
	notifications.OnCheckStateChange(checkWent(check, models.CheckStatusDown, models.CheckStatusUp))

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

	notifications.OnCheckStateChange(checkWent(check, models.CheckStatusUp, models.CheckStatusDown))
	first := findPageByDedupKey(t, dedupKey)
	if first == nil {
		t.Fatal("expected the first outage to open a page")
	}
	notifications.OnCheckStateChange(checkWent(check, models.CheckStatusDown, models.CheckStatusUp))

	notifications.OnCheckStateChange(checkWent(check, models.CheckStatusUp, models.CheckStatusDown))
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

	notifications.OnCheckStateChange(checkWent(check, models.CheckStatusUp, models.CheckStatusDown))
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

	notifications.OnCheckStateChange(checkWent(check, models.CheckStatusDown, models.CheckStatusUp))

	if status := reloadPage(t, page.Id).Status; status != models.PageStatusResolved {
		t.Fatalf("page status = %s, want resolved", status)
	}
}

// Losing the process after commit also loses every wakeup. The page and the
// ordinary channel delivery must already exist, and a replay must be a no-op.
func TestMonitorAlertCommitSurvivesLostWakeup(t *testing.T) {
	fixture := setupEscalatorDB(t)
	ruleID := seedCheckDownEscalationRule(t, fixture)
	notifications.RegisterMetricSeriesPager(ApplyMetricSeriesPage, Wake)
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
	fail := true
	synthetics.RegisterTransitionWriter(func(tx *sql.Tx, tr synthetics.StateTransition) (func(), error) {
		_, err := notifications.PersistCheckStateChange(tx, tr)
		if err == nil && fail {
			return nil, fmt.Errorf("injected failure before commit")
		}
		return nil, err
	})
	t.Cleanup(func() { synthetics.RegisterTransitionWriter(nil) })
	outcome := synthetics.Outcome{Status: models.CheckResultDown, ExecutedAt: now, ExecutedBy: "runner"}
	checkState := func(status string, pages, deliveries, claims int) {
		t.Helper()
		var gotStatus string
		var gotPages, gotDeliveries, gotClaims int
		if err := db.DB.QueryRow("SELECT current_status, (SELECT COUNT(*) FROM pages WHERE rule_id = ?), (SELECT COUNT(*) FROM notification_outbox WHERE kind = 'rule'), (SELECT COUNT(*) FROM check_runs WHERE id = ?) FROM synthetic_checks WHERE id = ?", ruleID, run.Id, check.Id).Scan(&gotStatus, &gotPages, &gotDeliveries, &gotClaims); err != nil {
			t.Fatal(err)
		}
		if gotStatus != status || gotPages != pages || gotDeliveries != deliveries || gotClaims != claims {
			t.Fatalf("state=%s pages=%d deliveries=%d claims=%d", gotStatus, gotPages, gotDeliveries, gotClaims)
		}
	}
	if ok, err := synthetics.ProcessOutcome(t.Context(), run, "runner", outcome); err == nil || ok {
		t.Fatalf("expected rollback, got %v, %v", ok, err)
	}
	checkState(models.CheckStatusUp, 0, 0, 1)
	fail = false
	if ok, err := synthetics.ProcessOutcome(t.Context(), run, "runner", outcome); err != nil || !ok {
		t.Fatalf("retry: %v, %v", ok, err)
	}
	checkState(models.CheckStatusDown, 1, 1, 0)
	if ok, err := synthetics.ProcessOutcome(t.Context(), run, "runner", outcome); err != nil || ok {
		t.Fatalf("duplicate: %v, %v", ok, err)
	}
	checkState(models.CheckStatusDown, 1, 1, 0)
	run.Id = 0
	run.Id, err = db.ExecuteTransaction(func(tx *sql.Tx) (int, error) { return transactional.CheckRunRepository.Enqueue(tx, run) })
	if err != nil {
		t.Fatal(err)
	}
	outcome.Status = models.CheckResultUp
	if ok, err := synthetics.ProcessOutcome(t.Context(), run, "runner", outcome); err != nil || !ok {
		t.Fatalf("recovery: %v, %v", ok, err)
	}
	checkState(models.CheckStatusUp, 1, 2, 0)
	if page := findPageByDedupKey(t, fmt.Sprintf("%d|check:%d", ruleID, check.Id)); page != nil {
		t.Fatal("recovery left an open page")
	}
}
