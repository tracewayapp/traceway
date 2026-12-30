//go:build transactional_pg

package notifications

import (
	"context"
	"database/sql"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/dbtest"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
)

func setupPostgresRule(t *testing.T, channelType string, cooldownMinutes int) (*models.NotificationRuleWithChannel, int) {
	t.Helper()
	dbtest.SetupPostgres(t, "../migrations/pg")
	organizationId := 0
	rule := inTx(t, func(tx *sql.Tx) (*models.NotificationRuleWithChannel, error) {
		org, err := transactional.OrganizationRepository.Create(tx, "Acme", "UTC")
		if err != nil {
			return nil, err
		}
		organizationId = org.Id
		project, err := transactional.ProjectRepository.CreateWithOrganization(tx, "api", "opentelemetry", org.Id)
		if err != nil {
			return nil, err
		}
		now := time.Now().UTC()
		channelId, err := transactional.NotificationChannelRepository.Create(tx, &models.NotificationChannel{ProjectId: project.Id, Name: "Ops", ChannelType: channelType, Config: []byte("{}"), Enabled: true, CreatedAt: now, UpdatedAt: now})
		if err != nil {
			return nil, err
		}
		id, err := transactional.NotificationRuleRepository.Create(tx, &models.NotificationRule{ProjectId: project.Id, ChannelId: channelId, Name: "Errors", RuleType: "error_rate_threshold", Config: []byte("{}"), Enabled: true, CooldownMinutes: cooldownMinutes, CreatedAt: now, UpdatedAt: now})
		return &models.NotificationRuleWithChannel{Id: id, ProjectId: project.Id, ChannelId: channelId, Name: "Errors", RuleType: "error_rate_threshold", Config: []byte("{}"), CooldownMinutes: cooldownMinutes, ChannelType: channelType}, err
	})
	return rule, organizationId
}

// Every instance can receive an upload with the same error at the same moment.
func TestOneOfManyInstancesAlertsAboutAnErrorPostgres(t *testing.T) {
	rule, _ := setupPostgresRule(t, "slack", 15)
	t.Cleanup(func() { ClearRuleState(rule.Id) })
	for round, hash := range []string{"an error", "another error", "a \x00 name \xff"} {
		key := errorDedupKey(rule.Id, hash)
		start := make(chan struct{})
		var wg sync.WaitGroup
		for range 8 {
			wg.Go(func() {
				<-start
				dispatchEvent(context.Background(), rule, key, Message{Subject: "s"})
			})
		}
		close(start)
		wg.Wait()
		var queued int
		if err := db.DB.QueryRow("SELECT COUNT(*) FROM notification_outbox").Scan(&queued); err != nil || queued != round+1 {
			t.Fatalf("%q: %d deliveries, want %d (err %v)", hash, queued, round+1, err)
		}
	}
}

// waitUntilBlocked returns once another connection waits for a lock the given
// backend holds, and fails if passed closes first.
func waitUntilBlocked(t *testing.T, holder int, passed <-chan struct{}) {
	t.Helper()
	deadline := time.After(10 * time.Second)
	for {
		var blocked bool
		if err := db.DB.QueryRow("SELECT EXISTS (SELECT 1 FROM pg_stat_activity WHERE $1 = ANY(pg_blocking_pids(pid)))", holder).Scan(&blocked); err != nil {
			t.Error(err)
			return
		}
		if blocked {
			return
		}
		select {
		case <-passed:
			t.Error("the alert claimed its cooldown while the rule was being edited")
			return
		case <-deadline:
			t.Error("the alert never reached the rule's lock")
			return
		case <-time.After(5 * time.Millisecond):
		}
	}
}

// An edit resets the cooldown. An alert that is under way must neither claim it
// in between nor claim it again afterwards.
func TestAlertWaitsForARuleEditPostgres(t *testing.T) {
	rule, _ := setupPostgresRule(t, "slack", 15)
	t.Cleanup(func() { ClearRuleState(rule.Id) })
	edited := *rule
	edited.Config = []byte(`{"thresholdPercent":5}`)
	claimed := make(chan struct{})
	alert := &EvalResult{Fired: true, Message: Message{Subject: "error rate"}, guard: func(*sql.Tx, evaluatedRule) (bool, error) {
		close(claimed)
		return true, nil
	}}
	var wg sync.WaitGroup
	var sent atomic.Bool
	inTx(t, func(tx *sql.Tx) (struct{}, error) {
		var editor int
		if err := tx.QueryRow("SELECT pg_backend_pid()").Scan(&editor); err != nil {
			return struct{}{}, err
		}
		if _, err := transactional.NotificationRuleRepository.FindByIdForUpdate(tx, rule.Id); err != nil {
			return struct{}{}, err
		}
		wg.Go(func() { sent.Store(dispatchPolled(context.Background(), rule, alert)) })
		waitUntilBlocked(t, editor, claimed)
		_, err := tx.Exec("UPDATE notification_rules SET config = $1 WHERE id = $2", string(edited.Config), rule.Id)
		return struct{}{}, err
	})
	wg.Wait()
	if sent.Load() {
		t.Error("an alert about the condition before the edit was sent after it")
	}
	if inTx(t, func(tx *sql.Tx) (*models.NotificationCooldown, error) {
		return transactional.NotificationCooldownRepository.Find(tx, rule.Id, "")
	}) != nil {
		t.Error("the edited rule starts in a cooldown")
	}
	if !dispatchPolled(context.Background(), &edited, &EvalResult{Fired: true, Message: Message{Subject: "error rate"}}) {
		t.Error("the next poll should send")
	}
}

// PostgreSQL refuses a NUL and invalid UTF-8 in text, which client-supplied
// endpoint names can hold.
func TestUnstorableNameDoesNotBlockTheOtherMessagesPostgres(t *testing.T) {
	rule, organizationId := setupPostgresRule(t, "escalation", 15)
	stubRulePager(t, func(tx *sql.Tx, rule *models.NotificationRuleWithChannel, msg Message) (bool, error) {
		now := time.Now().UTC()
		_, err := transactional.PageRepository.Create(tx, &models.Page{
			OrganizationId: organizationId, ProjectId: rule.ProjectId, RuleId: &rule.Id, PolicySnapshot: models.JSONText("{}"),
			Subject: msg.Subject, Body: msg.Body, URL: msg.URL, DedupKey: models.RulePageDedupKey(rule.Id, msg.DedupToken),
			Status: models.PageStatusOpen, LastEventAt: now, CreatedAt: now, UpdatedAt: now,
		})
		return err == nil, err
	})
	var messages []Message
	for _, endpoint := range []string{"GET /a", "GET /\x00b", "GET /\xffc"} {
		messages = append(messages, buildImpactScoreHighMessage(endpoint, 0.6, "errors", "api"))
	}
	if !dispatchPolled(context.Background(), rule, &EvalResult{Fired: true, Messages: messages}) {
		t.Fatal("the alert was not sent")
	}
}
