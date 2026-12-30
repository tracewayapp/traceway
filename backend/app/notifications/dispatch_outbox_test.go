//go:build !transactional_pg && !telemetry_ch && !telemetry_duckdb

package notifications

import (
	"context"
	"database/sql"
	"encoding/json"
	"fmt"
	"strings"
	"testing"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/config"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/dbtest"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
)

type dispatchFixture struct {
	Rule    *models.NotificationRuleWithChannel
	Channel *models.NotificationChannel
}

func setupDispatchDB(t *testing.T) *dispatchFixture {
	t.Helper()

	dbtest.SetupSQLite(t)
	t.Cleanup(func() {
		cooldowns.mu.Lock()
		cooldowns.fired = make(map[int]time.Time)
		cooldowns.mu.Unlock()
	})

	fixture := &dispatchFixture{}
	_, err := db.ExecuteTransaction(func(tx *sql.Tx) (struct{}, error) {
		org, err := transactional.OrganizationRepository.Create(tx, "Acme", "UTC")
		if err != nil {
			return struct{}{}, err
		}
		project, err := transactional.ProjectRepository.CreateWithOrganization(tx, "api", "gin", org.Id)
		if err != nil {
			return struct{}{}, err
		}
		now := time.Now().UTC()
		channel := &models.NotificationChannel{
			ProjectId:   project.Id,
			Name:        "Ops Slack",
			ChannelType: "slack",
			Config:      []byte(`{"webhookUrl":"https://hooks.example.com/original"}`),
			Enabled:     true,
			CreatedAt:   now,
			UpdatedAt:   now,
		}
		channelId, err := transactional.NotificationChannelRepository.Create(tx, channel)
		if err != nil {
			return struct{}{}, err
		}
		channel.Id = channelId
		fixture.Channel = channel
		ruleId, err := transactional.NotificationRuleRepository.Create(tx, &models.NotificationRule{
			ProjectId: project.Id, ChannelId: channelId, Name: "New errors", RuleType: "new_error",
			Config: []byte("{}"), Enabled: true, CooldownMinutes: 15, CreatedAt: now, UpdatedAt: now,
		})
		if err != nil {
			return struct{}{}, err
		}
		fixture.Rule = &models.NotificationRuleWithChannel{
			Id: ruleId, ProjectId: project.Id, ChannelId: channelId,
			Name: "New errors", RuleType: "new_error", Config: []byte("{}"), CooldownMinutes: 15,
			ChannelType: "slack", ChannelName: "Ops Slack",
		}
		return struct{}{}, nil
	})
	if err != nil {
		t.Fatalf("seed: %v", err)
	}
	return fixture
}

func outboxRows(t *testing.T) []*models.OutboxDelivery {
	t.Helper()
	rows, err := db.ExecuteTransaction(func(tx *sql.Tx) ([]*models.OutboxDelivery, error) {
		return transactional.OutboxRepository.FindDue(tx, time.Now().UTC().Add(time.Minute), 100)
	})
	if err != nil {
		t.Fatalf("load outbox rows: %v", err)
	}
	return rows
}

func removeChannel(t *testing.T) {
	t.Helper()
	for _, statement := range []string{"PRAGMA foreign_keys = OFF", "DELETE FROM notification_channels", "PRAGMA foreign_keys = ON"} {
		if _, err := db.DB.Exec(statement); err != nil {
			t.Fatal(err)
		}
	}
}

func TestDispatchEnqueuesSnapshot(t *testing.T) {
	fixture := setupDispatchDB(t)

	if !dispatchPolled(context.Background(), fixture.Rule, &EvalResult{Fired: true, Message: Message{Subject: "s", Body: "b", Severity: SeverityCritical}}) {
		t.Fatal("dispatch should report a durable enqueue")
	}
	rows := outboxRows(t)
	if len(rows) != 1 {
		t.Fatalf("expected 1 outbox row, got %d", len(rows))
	}
	row := rows[0]
	if row.AdapterType != "slack" || string(row.AdapterConfig) != `{"webhookUrl":"https://hooks.example.com/original"}` {
		t.Errorf("snapshot mismatch: %s %s", row.AdapterType, row.AdapterConfig)
	}
	if row.RuleId == nil || *row.RuleId != fixture.Rule.Id || row.ChannelName != "Ops Slack" {
		t.Errorf("bookkeeping fields wrong: %+v", row)
	}

	// Mutating the channel after enqueue must not affect the queued row.
	_, err := db.ExecuteTransaction(func(tx *sql.Tx) (struct{}, error) {
		fixture.Channel.Config = []byte(`{"webhookUrl":"https://hooks.example.com/CHANGED"}`)
		return struct{}{}, transactional.NotificationChannelRepository.Update(tx, fixture.Channel)
	})
	if err != nil {
		t.Fatalf("update channel: %v", err)
	}
	if row := outboxRows(t)[0]; string(row.AdapterConfig) != `{"webhookUrl":"https://hooks.example.com/original"}` {
		t.Errorf("queued row changed after channel edit: %s", row.AdapterConfig)
	}

	if cooldowns.canFire(fixture.Rule.Id, fixture.Rule.CooldownMinutes) {
		t.Error("cooldown should be recorded at enqueue")
	}
}

func TestDispatchFailureLeavesNoCooldown(t *testing.T) {
	fixture := setupDispatchDB(t)
	removeChannel(t)

	if dispatchPolled(context.Background(), fixture.Rule, &EvalResult{Fired: true, Message: Message{Subject: "s"}}) {
		t.Fatal("dispatch with a dangling channel should fail")
	}
	if len(outboxRows(t)) != 0 {
		t.Error("no outbox row should exist after a failed dispatch")
	}
	if !cooldowns.canFire(fixture.Rule.Id, fixture.Rule.CooldownMinutes) {
		t.Error("cooldown must not be recorded when dispatch fails")
	}
}

func TestDispatchChannelLoadFailureRecordsAppliedSeverityAndURL(t *testing.T) {
	fixture := setupDispatchDB(t)
	removeChannel(t)
	fixture.Rule.Severity = "warning"
	setAppBaseURL(t, "https://traceway.example.com/")

	if dispatch(context.Background(), fixture.Rule, []Message{{
		Subject:  "s",
		Severity: SeverityCritical,
		URL:      "/issues/0123456789abcdef",
	}}) {
		t.Fatal("dispatch with a dangling channel should fail")
	}

	deadline := time.Now().Add(2 * time.Second)
	var rows []*models.NotificationHistoryEntry
	for {
		var err error
		rows, _, err = telemetry.FiredNotificationRepository.FindByProject(context.Background(), fixture.Rule.ProjectId, 1, 10, "", nil, nil)
		if err != nil {
			t.Fatalf("load history: %v", err)
		}
		if len(rows) > 0 || !time.Now().Before(deadline) {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}
	if len(rows) != 1 {
		t.Fatalf("expected 1 history row, got %d", len(rows))
	}
	row := rows[0]
	if row.Severity != "warning" {
		t.Errorf("severity = %q, want warning", row.Severity)
	}
	if want := "https://traceway.example.com/issues/0123456789abcdef?projectId=" + fixture.Rule.ProjectId.String(); row.URL != want {
		t.Errorf("URL = %q, want %s", row.URL, want)
	}
	if row.Status != "failed" {
		t.Errorf("status = %q, want failed", row.Status)
	}
	if want := fmt.Sprintf("channel %d not found", fixture.Channel.Id); row.ErrorMessage != want {
		t.Errorf("error = %q, want %q", row.ErrorMessage, want)
	}
}

func TestSeedCooldownsIncludesOutbox(t *testing.T) {
	fixture := setupDispatchDB(t)

	if !dispatch(context.Background(), fixture.Rule, []Message{{Subject: "s"}}) {
		t.Fatal("dispatch failed")
	}
	// Fresh tracker simulating a restart before any terminal outcome exists.
	cooldowns.mu.Lock()
	cooldowns.fired = make(map[int]time.Time)
	cooldowns.mu.Unlock()

	enqueued, err := db.ExecuteTransaction(func(tx *sql.Tx) (map[int]time.Time, error) {
		return transactional.OutboxRepository.LastEnqueuedPerRule(tx)
	})
	if err != nil {
		t.Fatalf("seed query: %v", err)
	}
	cooldowns.seed(enqueued)
	if cooldowns.canFire(fixture.Rule.Id, fixture.Rule.CooldownMinutes) {
		t.Error("outbox-backed seeding should keep the rule in cooldown after restart")
	}
}

func setAppBaseURL(t *testing.T, base string) {
	t.Helper()
	previous := config.Config.AppBaseURL
	config.Config.AppBaseURL = base
	t.Cleanup(func() { config.Config.AppBaseURL = previous })
}

func queuedMessage(t *testing.T) Message {
	t.Helper()
	rows := outboxRows(t)
	if len(rows) != 1 {
		t.Fatalf("expected 1 outbox row, got %d", len(rows))
	}
	var msg Message
	if err := json.Unmarshal(rows[0].Message, &msg); err != nil {
		t.Fatalf("decode queued message: %v", err)
	}
	return msg
}

// The link reaches an adapter two ways — the URL field, which webhook,
// telegram, pushover and sms render, and the "View details" body line, which
// is the only one Slack and GitHub ever show — so both are asserted.
func TestDispatchDashboardLinks(t *testing.T) {
	cases := []struct {
		name string
		base string
		want string
	}{
		{"absolute when APP_BASE_URL is set", "https://traceway.example.com/", "https://traceway.example.com/issues/0123456789abcdef"},
		{"relative when it is not", "", "/issues/0123456789abcdef"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			fixture := setupDispatchDB(t)
			setAppBaseURL(t, tc.base)
			// The link names the rule's project, or it opens whichever project the reader last selected.
			tc.want += "?projectId=" + fixture.Rule.ProjectId.String()

			details := ExceptionDetails{Hash: "0123456789abcdef", ErrorType: "RuntimeError"}
			if !dispatch(context.Background(), fixture.Rule, []Message{buildNewErrorMessage(details, "api")}) {
				t.Fatal("dispatch failed")
			}
			msg := queuedMessage(t)
			if msg.URL != tc.want {
				t.Errorf("URL = %q, want %q", msg.URL, tc.want)
			}
			if !strings.Contains(msg.Body, "View details: "+tc.want) {
				t.Errorf("body lacks %q:\n%s", tc.want, msg.Body)
			}
		})
	}
}

// Issue #383: a recovery took the rule's severity, so it reached Slack in the
// alert's color; under Auto it was plain info blue.
func TestDispatchedCheckRecoveryIsInfoAndGreenInSlack(t *testing.T) {
	check := &models.SyntheticCheck{Id: 7, Name: "api health"}
	recovered := buildCheckRecoveredMessage(check, "api")
	cases := []struct {
		name         string
		ruleSeverity string
		msg          Message
		wantSeverity Severity
		wantColor    string
	}{
		{"recovery under a critical rule", "critical", recovered, SeverityInfo, "#4CAF50"},
		{"recovery under an Auto rule", "", recovered, SeverityInfo, "#4CAF50"},
		{"alert under a warning rule", "warning", buildCheckDownMessage(check, "connection refused", "api"), SeverityWarning, "#FF9800"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			fixture := setupDispatchDB(t)
			if _, err := db.DB.Exec("UPDATE notification_rules SET rule_type = 'check_down', severity = ?", tc.ruleSeverity); err != nil {
				t.Fatal(err)
			}
			fixture.Rule.RuleType = "check_down"

			if !dispatch(context.Background(), fixture.Rule, []Message{tc.msg}) {
				t.Fatal("dispatch failed")
			}
			msg := queuedMessage(t)
			if msg.Severity != tc.wantSeverity {
				t.Errorf("queued severity = %q, want %q", msg.Severity, tc.wantSeverity)
			}
			if color := sentSlackColor(t, msg); color != tc.wantColor {
				t.Errorf("Slack color = %s, want %s", color, tc.wantColor)
			}
		})
	}
}
