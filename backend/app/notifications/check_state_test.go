//go:build !transactional_pg && !telemetry_ch && !telemetry_duckdb

package notifications

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"slices"
	"testing"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
	"github.com/tracewayapp/traceway/backend/v2/app/synthetics"
)

func seedCheckDownRule(t *testing.T, fixture *dispatchFixture, snoozedUntil *time.Time) int {
	t.Helper()
	return seedCheckDownRuleOn(t, fixture.Channel.Id, snoozedUntil)
}

func seedCheckDownRuleOn(t *testing.T, channelId int, snoozedUntil *time.Time) int {
	t.Helper()
	ruleId, err := db.ExecuteTransaction(func(tx *sql.Tx) (int, error) {
		now := time.Now().UTC()
		rule := &models.NotificationRule{
			ChannelId:       channelId,
			Name:            "Monitors",
			RuleType:        "check_down",
			Config:          []byte(`{}`),
			Enabled:         true,
			CooldownMinutes: 15,
			SnoozedUntil:    snoozedUntil,
			CreatedAt:       now,
			UpdatedAt:       now,
		}
		channel, err := transactional.NotificationChannelRepository.FindById(tx, channelId)
		if err != nil {
			return 0, err
		}
		rule.ProjectId = channel.ProjectId
		return transactional.NotificationRuleRepository.Create(tx, rule)
	})
	if err != nil {
		t.Fatalf("seed rule: %v", err)
	}
	t.Cleanup(func() { ClearRuleState(ruleId) })
	return ruleId
}

func queuedSubjects(t *testing.T) []string {
	t.Helper()
	rows := outboxRows(t)
	slices.SortFunc(rows, func(a, b *models.OutboxDelivery) int { return a.Id - b.Id })
	subjects := make([]string, 0, len(rows))
	for _, row := range rows {
		var msg Message
		if err := json.Unmarshal(row.Message, &msg); err != nil {
			t.Fatalf("decode queued message: %v", err)
		}
		subjects = append(subjects, msg.Subject)
	}
	return subjects
}

func checkWent(check models.SyntheticCheck, from, to string) synthetics.StateTransition {
	return synthetics.StateTransition{Check: check, From: from, To: to, ErrorMsg: "connection refused", At: time.Now().UTC()}
}

// persistTransition does what synthetics.ProcessOutcome does with the writer:
// schedule inside a transaction, then run the post-commit work.
func persistTransition(t *testing.T, transition synthetics.StateTransition) {
	t.Helper()
	afterCommit, err := db.ExecuteTransaction(func(tx *sql.Tx) (func(), error) {
		return PersistCheckStateChange(tx, transition)
	})
	if err != nil {
		t.Fatalf("persist transition: %v", err)
	}
	afterCommit()
}

// Issue #387: the cooldown swallowed the alert for an outage that began inside
// it, and nothing fired again for as long as that outage lasted.
func TestCheckDownAlertsForEveryOutage(t *testing.T) {
	fixture := setupDispatchDB(t)
	seedCheckDownRule(t, fixture, nil)
	check := models.SyntheticCheck{Id: 7, ProjectId: fixture.Channel.ProjectId, Name: "api health", ConsecutiveFailures: 1}

	persistTransition(t, checkWent(check, models.CheckStatusUp, models.CheckStatusDown))
	persistTransition(t, checkWent(check, models.CheckStatusDown, models.CheckStatusUp))
	persistTransition(t, checkWent(check, models.CheckStatusUp, models.CheckStatusDown))
	persistTransition(t, checkWent(check, models.CheckStatusDown, models.CheckStatusUp))

	want := []string{
		`[api] Check "api health" is down`,
		`[api] Check "api health" recovered`,
		`[api] Check "api health" is down`,
		`[api] Check "api health" recovered`,
	}
	if got := queuedSubjects(t); !slices.Equal(got, want) {
		t.Errorf("queued notifications:\n got %q\nwant %q", got, want)
	}
}

func TestMonitorsAlertIndependently(t *testing.T) {
	fixture := setupDispatchDB(t)
	seedCheckDownRule(t, fixture, nil)
	first := models.SyntheticCheck{Id: 7, ProjectId: fixture.Channel.ProjectId, Name: "first"}
	second := models.SyntheticCheck{Id: 8, ProjectId: fixture.Channel.ProjectId, Name: "second"}
	persistTransition(t, checkWent(first, models.CheckStatusUp, models.CheckStatusDown))
	persistTransition(t, checkWent(second, models.CheckStatusUp, models.CheckStatusDown))
	persistTransition(t, checkWent(first, models.CheckStatusDown, models.CheckStatusUp))
	persistTransition(t, checkWent(first, models.CheckStatusUp, models.CheckStatusDown))
	want := []string{`[api] Check "first" is down`, `[api] Check "second" is down`, `[api] Check "first" recovered`, `[api] Check "first" is down`}
	if got := queuedSubjects(t); !slices.Equal(got, want) {
		t.Errorf("queued notifications: got %q, want %q", got, want)
	}
}

func TestSnoozedCheckDownRuleSendsNothing(t *testing.T) {
	fixture := setupDispatchDB(t)
	snoozedUntil := time.Now().UTC().Add(time.Hour)
	seedCheckDownRule(t, fixture, &snoozedUntil)
	check := models.SyntheticCheck{Id: 7, ProjectId: fixture.Channel.ProjectId, Name: "api health", ConsecutiveFailures: 1}

	persistTransition(t, checkWent(check, models.CheckStatusUp, models.CheckStatusDown))
	persistTransition(t, checkWent(check, models.CheckStatusDown, models.CheckStatusUp))

	if got := queuedSubjects(t); len(got) != 0 {
		t.Errorf("a snoozed rule must stay silent, queued %q", got)
	}
}

func TestSnoozedRecoveryDoesNotHoldBackTheNextOutage(t *testing.T) {
	fixture := setupDispatchDB(t)
	ruleId := seedCheckDownRule(t, fixture, nil)
	check := models.SyntheticCheck{Id: 7, ProjectId: fixture.Channel.ProjectId, Name: "api health"}
	persistTransition(t, checkWent(check, models.CheckStatusUp, models.CheckStatusDown))
	setSnooze := func(until *time.Time) {
		t.Helper()
		_, err := db.ExecuteTransaction(func(tx *sql.Tx) (struct{}, error) {
			return struct{}{}, transactional.NotificationRuleRepository.UpdateSnoozedUntil(tx, ruleId, until)
		})
		if err != nil {
			t.Fatal(err)
		}
	}
	until := time.Now().UTC().Add(time.Hour)
	setSnooze(&until)
	persistTransition(t, checkWent(check, models.CheckStatusDown, models.CheckStatusUp))
	setSnooze(nil)
	persistTransition(t, checkWent(check, models.CheckStatusUp, models.CheckStatusDown))
	want := []string{`[api] Check "api health" is down`, `[api] Check "api health" is down`}
	if got := queuedSubjects(t); !slices.Equal(got, want) {
		t.Errorf("queued notifications: got %q, want %q", got, want)
	}
}

// A rule whose alert cannot be scheduled is skipped and recorded as failed.
// The other rules of the monitor still alert.
func TestFailingCheckRuleDoesNotSilenceOthers(t *testing.T) {
	fixture := setupDispatchDB(t)
	seedCheckDownRule(t, fixture, nil)
	brokenChannel, err := db.ExecuteTransaction(func(tx *sql.Tx) (int, error) {
		now := time.Now().UTC()
		return transactional.NotificationChannelRepository.Create(tx, &models.NotificationChannel{ProjectId: fixture.Channel.ProjectId, Name: "On-call", ChannelType: "escalation", Config: []byte(`{"policyId":1}`), Enabled: true, CreatedAt: now, UpdatedAt: now})
	})
	if err != nil {
		t.Fatal(err)
	}
	brokenRule := seedCheckDownRuleOn(t, brokenChannel, nil)
	previous := rulePager
	rulePager = func(*sql.Tx, json.RawMessage, *models.NotificationRuleWithChannel, Message) (bool, error) {
		return false, errors.New("escalation policy 1 not found")
	}
	t.Cleanup(func() { rulePager = previous })

	check := models.SyntheticCheck{Id: 7, ProjectId: fixture.Channel.ProjectId, Name: "api health", ConsecutiveFailures: 1}
	persistTransition(t, checkWent(check, models.CheckStatusUp, models.CheckStatusDown))

	if got, want := queuedSubjects(t), []string{`[api] Check "api health" is down`}; !slices.Equal(got, want) {
		t.Errorf("queued notifications: got %q, want %q", got, want)
	}
	rows, _, err := telemetry.FiredNotificationRepository.FindByProject(context.Background(), fixture.Channel.ProjectId, 1, 10, "", nil, nil)
	if err != nil {
		t.Fatal(err)
	}
	if len(rows) != 1 || rows[0].RuleId != brokenRule || rows[0].Status != "failed" || rows[0].ErrorMessage != "escalation policy 1 not found" {
		t.Fatalf("history = %+v, want one failed row for rule %d", rows, brokenRule)
	}
}

// A probe can outlast a snooze. Whether the rule is muted is decided when the
// alert is scheduled, not when the probe ran, or the outage would go unsent:
// the next failed probe is no transition.
func TestSnoozeIsReadWhenTheAlertIsScheduled(t *testing.T) {
	fixture := setupDispatchDB(t)
	snoozedUntil := time.Now().UTC().Add(-time.Second)
	seedCheckDownRule(t, fixture, &snoozedUntil)
	check := models.SyntheticCheck{Id: 7, ProjectId: fixture.Channel.ProjectId, Name: "api health", ConsecutiveFailures: 1}
	transition := checkWent(check, models.CheckStatusUp, models.CheckStatusDown)
	transition.At = snoozedUntil.Add(-10 * time.Second)

	persistTransition(t, transition)

	if got, want := queuedSubjects(t), []string{`[api] Check "api health" is down`}; !slices.Equal(got, want) {
		t.Errorf("queued notifications: got %q, want %q", got, want)
	}
}

// Committing a recovery without resolving the outage's page would keep paging
// on-call, so that failure rolls the run back for a retry instead.
func TestRecoveryThatCannotResolveItsPageFailsTheRun(t *testing.T) {
	fixture := setupDispatchDB(t)
	pageChannel, err := db.ExecuteTransaction(func(tx *sql.Tx) (int, error) {
		now := time.Now().UTC()
		return transactional.NotificationChannelRepository.Create(tx, &models.NotificationChannel{ProjectId: fixture.Channel.ProjectId, Name: "On-call", ChannelType: "escalation", Config: []byte(`{"policyId":1}`), Enabled: true, CreatedAt: now, UpdatedAt: now})
	})
	if err != nil {
		t.Fatal(err)
	}
	seedCheckDownRuleOn(t, pageChannel, nil)
	previous := rulePager
	rulePager = func(_ *sql.Tx, _ json.RawMessage, _ *models.NotificationRuleWithChannel, msg Message) (bool, error) {
		if msg.Recovered {
			return false, errors.New("database is locked")
		}
		return true, nil
	}
	t.Cleanup(func() { rulePager = previous })
	check := models.SyntheticCheck{Id: 7, ProjectId: fixture.Channel.ProjectId, Name: "api health"}

	persistTransition(t, checkWent(check, models.CheckStatusUp, models.CheckStatusDown))
	_, err = db.ExecuteTransaction(func(tx *sql.Tx) (func(), error) {
		return PersistCheckStateChange(tx, checkWent(check, models.CheckStatusDown, models.CheckStatusUp))
	})
	if err == nil {
		t.Fatal("a recovery that cannot resolve its page must fail the run")
	}
}
