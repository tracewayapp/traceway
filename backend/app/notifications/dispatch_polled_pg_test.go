//go:build transactional_pg

package notifications

import (
	"context"
	"database/sql"
	"fmt"
	"sync"
	"testing"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/dbtest"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
)

func TestPolledRuleConcurrentInstancesPostgres(t *testing.T) {
	dbtest.SetupPostgres(t, "../migrations/pg")
	rule, err := db.ExecuteTransaction(func(tx *sql.Tx) (*models.NotificationRuleWithChannel, error) {
		project, err := transactional.ProjectRepository.Create(tx, "api", "gin")
		if err != nil {
			return nil, err
		}
		now := time.Now().UTC()
		channelId, err := transactional.NotificationChannelRepository.Create(tx, &models.NotificationChannel{ProjectId: project.Id, Name: "Ops", ChannelType: "slack", Config: []byte(`{}`), Enabled: true, CreatedAt: now, UpdatedAt: now})
		if err != nil {
			return nil, err
		}
		if _, err := transactional.NotificationRuleRepository.Create(tx, &models.NotificationRule{ProjectId: project.Id, ChannelId: channelId, Name: "errors", RuleType: "error_rate_threshold", Config: []byte(`{}`), Enabled: true, CooldownMinutes: 60, CreatedAt: now, UpdatedAt: now}); err != nil {
			return nil, err
		}
		rules, err := transactional.NotificationRuleRepository.FindEnabledPolledRules(tx)
		if err != nil {
			return nil, err
		}
		if len(rules) != 1 {
			return nil, fmt.Errorf("%d polled rules, want 1", len(rules))
		}
		return rules[0], nil
	})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { ClearRuleState(rule.Id) })

	fire := func() int {
		var wg sync.WaitGroup
		sent := make([]bool, 8)
		for i := range sent {
			wg.Go(func() {
				sent[i] = dispatchPolled(context.Background(), rule, Message{Subject: "s"}, "") == alertSent
			})
		}
		wg.Wait()
		n := 0
		for _, ok := range sent {
			if ok {
				n++
			}
		}
		return n
	}
	if n := fire(); n != 1 {
		t.Fatalf("%d of 8 instances sent the first alert, want 1", n)
	}
	if _, err := db.DB.Exec("UPDATE notification_rule_cooldowns SET last_fired_at = NOW() - INTERVAL '61 minutes'"); err != nil {
		t.Fatal(err)
	}
	if n := fire(); n != 1 {
		t.Fatalf("%d of 8 instances sent again after the cooldown, want 1", n)
	}
	if outcome := dispatchPolled(context.Background(), rule, Message{Subject: "s"}, "GET /\x00\xff"); outcome != alertSent {
		t.Fatalf("outcome %d for an endpoint Postgres cannot store as is, want it sent", outcome)
	}
	var queued int
	if err := db.DB.QueryRow("SELECT COUNT(*) FROM notification_outbox WHERE rule_id = $1", rule.Id).Scan(&queued); err != nil || queued != 3 {
		t.Fatalf("%d outbox rows, want 3 (err=%v)", queued, err)
	}
}
