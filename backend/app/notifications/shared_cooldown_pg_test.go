//go:build transactional_pg

package notifications

import (
	"context"
	"database/sql"
	"encoding/json"
	"os"
	"sync"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/dbtest"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
)

func pgTx[T any](t *testing.T, fn func(tx *sql.Tx) (T, error)) T {
	t.Helper()
	result, err := db.ExecuteTransaction(fn)
	if err != nil {
		t.Fatal(err)
	}
	return result
}

func setupPostgresRule(t *testing.T, channelType string, cooldownMinutes int) (*models.NotificationRuleWithChannel, int) {
	t.Helper()
	dbtest.SetupPostgres(t, "../migrations/pg")
	organizationId := 0
	rule := pgTx(t, func(tx *sql.Tx) (*models.NotificationRuleWithChannel, error) {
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

func dispatchAtOnce(rule *models.NotificationRuleWithChannel, instances int, token string) (sent int) {
	var wg sync.WaitGroup
	results := make([]bool, instances)
	start := make(chan struct{})
	for i := range instances {
		wg.Go(func() {
			<-start
			results[i] = dispatch(context.Background(), rule, []Message{{Subject: "error rate"}}, claimCooldown(rule, token, nil))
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
		return pgTx(t, func(tx *sql.Tx) (int, error) {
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
	seed, err := os.ReadFile("../migrations/pg/0190_seed_notification_rule_cooldowns.up.sql")
	if err != nil {
		t.Fatal(err)
	}
	exec(string(seed))
	if sent := dispatchAtOnce(rule, 8, ""); sent != 0 {
		t.Fatal("a rule that alerted before the upgrade must still be cooling down after it")
	}
}

// A page references its rule, so its insert waits for a rule edit, which in turn
// deletes the cooldown the alert claimed. Only a common lock order keeps the two
// from deadlocking.
func TestDispatchDoesNotDeadlockWithARuleEditPostgres(t *testing.T) {
	rule, organizationId := setupPostgresRule(t, "escalation", 15)
	previous := rulePager
	rulePager = func(tx *sql.Tx, _ json.RawMessage, _ *models.NotificationRuleWithChannel, msg Message) (bool, error) {
		now := time.Now().UTC()
		_, err := transactional.PageRepository.Create(tx, &models.Page{
			OrganizationId: organizationId, ProjectId: rule.ProjectId, RuleId: &rule.Id, PolicySnapshot: models.JSONText("{}"), Subject: msg.Subject,
			Status: models.PageStatusOpen, DedupKey: uuid.NewString(), LastEventAt: now, CreatedAt: now, UpdatedAt: now,
		})
		return err == nil, err
	}
	t.Cleanup(func() { rulePager = previous })

	pgTx(t, func(tx *sql.Tx) (bool, error) {
		claimed, _, err := transactional.NotificationRuleCooldownRepository.Claim(tx, rule.Id, "", 0, time.Now().Add(-time.Hour))
		return claimed, err
	})
	claimed := make(chan struct{})
	signal := func(*sql.Tx) (bool, error) {
		close(claimed)
		return true, nil
	}
	var wg sync.WaitGroup
	sent := false
	_, err := db.ExecuteTransaction(func(tx *sql.Tx) (struct{}, error) {
		if _, err := transactional.NotificationRuleRepository.FindByIdForUpdate(tx, rule.Id); err != nil {
			return struct{}{}, err
		}
		wg.Go(func() {
			sent = dispatch(context.Background(), rule, []Message{{Subject: "error rate"}}, claimCooldown(rule, "", nil), signal)
		})
		select {
		case <-claimed:
			t.Error("the alert claimed its cooldown while the rule was being edited")
		case <-time.After(300 * time.Millisecond):
		}
		return struct{}{}, transactional.NotificationRuleCooldownRepository.DeleteByRule(tx, rule.Id)
	})
	wg.Wait()
	if !sent || err != nil {
		t.Fatalf("sent = %v, edit error: %v", sent, err)
	}
}
