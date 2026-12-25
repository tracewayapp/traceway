//go:build transactional_pg

package notifications

import (
	"context"
	"database/sql"
	"os"
	"sync"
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
		return &models.NotificationRuleWithChannel{Id: id, ProjectId: project.Id, ChannelId: channelId, Name: "Errors", RuleType: "error_rate_threshold", CooldownMinutes: cooldownMinutes, ChannelType: channelType}, err
	})
	return rule, organizationId
}

func seedCooldownsFromHistory(t *testing.T) {
	t.Helper()
	seed, err := os.ReadFile("../migrations/pg/0190_seed_notification_rule_cooldowns.up.sql")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := db.DB.Exec(string(seed)); err != nil {
		t.Fatal(err)
	}
}

func dispatchAtOnce(rule *models.NotificationRuleWithChannel, instances int, token string) (sent int) {
	var wg sync.WaitGroup
	results := make([]bool, instances)
	start := make(chan struct{})
	for i := range instances {
		wg.Go(func() {
			<-start
			results[i] = dispatch(context.Background(), rule, []Message{{Subject: "error rate"}}, claimCooldown(rule, token))
		})
	}
	close(start)
	wg.Wait()
	for _, ok := range results {
		if ok {
			sent++
		}
	}
	return sent
}

func TestOneOfManyInstancesAlertsPostgres(t *testing.T) {
	rule, _ := setupPostgresRule(t, "slack", 15)
	deliveries := func() int {
		return inTx(t, func(tx *sql.Tx) (int, error) {
			var count int
			return count, tx.QueryRow("SELECT COUNT(*) FROM notification_outbox").Scan(&count)
		})
	}
	exec := func(query string, args ...any) {
		t.Helper()
		if _, err := db.DB.Exec(query, args...); err != nil {
			t.Fatal(err)
		}
	}

	for round, token := range []string{"", "", "an error", "another error"} {
		if sent := dispatchAtOnce(rule, 8, token); sent != 1 {
			t.Fatalf("round %d: %d of 8 instances alerted", round, sent)
		}
		if got := deliveries(); got != round+1 {
			t.Fatalf("round %d: got %d deliveries", round, got)
		}
		if sent := dispatchAtOnce(rule, 8, token); sent != 0 {
			t.Fatalf("round %d: %d instances alerted during the cooldown", round, sent)
		}
		exec("UPDATE notification_rule_cooldowns SET last_fired_at = NOW() - INTERVAL '16 minutes' WHERE token_key = ''")
	}

	exec("DELETE FROM notification_rule_cooldowns")
	seedCooldownsFromHistory(t)
	if sent := dispatchAtOnce(rule, 8, ""); sent != 0 {
		t.Fatal("a rule that alerted before the upgrade must still be cooling down after it")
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
	setupPostgresRule(t, "slack", 15)
	rule := inTx(t, transactional.NotificationRuleRepository.FindEnabledPolledRules)[0]
	claimed := make(chan struct{})
	signal := func(*sql.Tx) (bool, error) {
		close(claimed)
		return true, nil
	}
	var wg sync.WaitGroup
	sent := false
	inTx(t, func(tx *sql.Tx) (struct{}, error) {
		var editor int
		if err := tx.QueryRow("SELECT pg_backend_pid()").Scan(&editor); err != nil {
			return struct{}{}, err
		}
		if _, err := transactional.NotificationRuleRepository.FindByIdForUpdate(tx, rule.Id); err != nil {
			return struct{}{}, err
		}
		wg.Go(func() {
			sent = dispatch(context.Background(), rule, []Message{{Subject: "error rate"}}, unchangedRule(rule.Id, rule.UpdatedAt), claimCooldown(rule, ""), signal)
		})
		waitUntilBlocked(t, editor, claimed)
		return struct{}{}, transactional.NotificationRuleRepository.UpdateEnabled(tx, rule.Id, true)
	})
	wg.Wait()
	if sent {
		t.Error("an alert about the condition before the edit was sent after it")
	}
	if inTx(t, func(tx *sql.Tx) (*time.Time, error) {
		return transactional.NotificationRuleCooldownRepository.LastFired(tx, rule.Id)
	}) != nil {
		t.Error("the edited rule starts in a cooldown")
	}
	rule = inTx(t, transactional.NotificationRuleRepository.FindEnabledPolledRules)[0]
	if !dispatch(context.Background(), rule, []Message{{Subject: "error rate"}}, unchangedRule(rule.Id, rule.UpdatedAt), claimCooldown(rule, "")) {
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
	if !dispatch(context.Background(), rule, messages, claimCooldown(rule, "")) {
		t.Fatal("the alert was not sent")
	}

	if _, err := db.DB.Exec("DELETE FROM notification_rule_cooldowns"); err != nil {
		t.Fatal(err)
	}
	seedCooldownsFromHistory(t)
	if sent := dispatchAtOnce(rule, 1, ""); sent != 0 {
		t.Fatal("a rule that paged before the upgrade must still be cooling down after it")
	}
}
