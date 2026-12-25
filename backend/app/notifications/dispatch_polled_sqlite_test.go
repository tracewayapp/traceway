//go:build !transactional_pg && !telemetry_ch && !telemetry_duckdb

package notifications

import (
	"context"
	"database/sql"
	"encoding/json"
	"slices"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry"
)

const plainFreshnessRuleConfig = `{"metricName":"radius.freshness","operator":"gt","thresholdValue":600,"aggregation":"last","lookbackMinutes":5}`

// evaluateOnOtherInstance polls as an instance that has not fired the rule:
// the databases are shared, the evaluator's memory is not.
func evaluateOnOtherInstance(t *testing.T, ruleId int) {
	t.Helper()
	ClearRuleState(ruleId)
	evaluatePolledRules(context.Background())
}

func stubPolledEvaluator(t *testing.T, ruleType string, evaluator RuleEvaluator) {
	t.Helper()
	previous := polledEvaluators[ruleType]
	polledEvaluators[ruleType] = evaluator
	t.Cleanup(func() { polledEvaluators[ruleType] = previous })
}

// Issue #596: every instance kept the cooldown in its own memory, so each one
// sent the alert.
func TestPolledRuleNotifiesOncePerCooldownAcrossInstances(t *testing.T) {
	f := setupMetricSeries(t)
	rule := f.newRule(t, plainFreshnessRuleConfig)
	f.report(t, "a", 900, time.Minute)

	countForRule := func() int {
		n := 0
		for _, row := range outboxRows(t) {
			if row.RuleId != nil && *row.RuleId == rule.Id {
				n++
			}
		}
		return n
	}

	evaluatePolledRules(context.Background())
	evaluateOnOtherInstance(t, rule.Id)
	evaluateOnOtherInstance(t, rule.Id)
	if got := countForRule(); got != 1 {
		t.Fatalf("three instances queued %d notifications in one cooldown, want 1", got)
	}

	firedAt := time.Now().UTC().Add(-29 * time.Minute)
	if _, err := db.DB.Exec("UPDATE notification_rule_cooldowns SET last_fired_at = ? WHERE rule_id = ?", firedAt, rule.Id); err != nil {
		t.Fatal(err)
	}
	evaluateOnOtherInstance(t, rule.Id)
	if got := countForRule(); got != 1 {
		t.Fatalf("%d notifications before the cooldown ended, want 1", got)
	}
	cooldowns.mu.RLock()
	remembered := cooldowns.fired[rule.Id]
	cooldowns.mu.RUnlock()
	if !remembered.Equal(firedAt) {
		t.Fatalf("the instance cools down from %v, want the time the notification was sent, %v", remembered, firedAt)
	}

	if _, err := db.DB.Exec("UPDATE notification_rule_cooldowns SET last_fired_at = ? WHERE rule_id = ?", firedAt.Add(-2*time.Minute), rule.Id); err != nil {
		t.Fatal(err)
	}
	evaluateOnOtherInstance(t, rule.Id)
	if got := countForRule(); got != 2 {
		t.Fatalf("%d notifications after the cooldown ended, want 2", got)
	}
}

func TestPolledRuleSendsEveryEndpointOfOneEvaluation(t *testing.T) {
	fixture := setupSLORuleDB(t, "impact_score_critical", `{}`, 60)
	stubPolledEvaluator(t, "impact_score_critical", func(context.Context, *models.NotificationRule, uuid.UUID) (*EvalResult, error) {
		return &EvalResult{Fired: true, Messages: []Message{{Subject: "GET /a", DedupToken: "GET /a"}, {Subject: "GET /b", DedupToken: "GET /b"}}}, nil
	})

	evaluatePolledRules(context.Background())
	evaluateOnOtherInstance(t, fixture.Rule.Id)
	if got := queuedSubjects(t); !slices.Equal(got, []string{"GET /a", "GET /b"}) {
		t.Fatalf("queued %v, want each endpoint once", got)
	}
}

func TestPolledRuleFailedDispatchLeavesNoCooldown(t *testing.T) {
	fixture := setupSLORuleDB(t, "error_rate_threshold", `{}`, 60)
	stubPolledEvaluator(t, "error_rate_threshold", func(context.Context, *models.NotificationRule, uuid.UUID) (*EvalResult, error) {
		return &EvalResult{Fired: true, Message: Message{Subject: "errors"}}, nil
	})
	if _, err := db.DB.Exec("ALTER TABLE notification_outbox RENAME TO notification_outbox_away"); err != nil {
		t.Fatal(err)
	}
	evaluatePolledRules(context.Background())
	if _, err := db.DB.Exec("ALTER TABLE notification_outbox_away RENAME TO notification_outbox"); err != nil {
		t.Fatal(err)
	}
	if !cooldowns.canFire(fixture.Rule.Id, fixture.Rule.CooldownMinutes) {
		t.Fatal("a failed dispatch must not start the cooldown")
	}

	evaluatePolledRules(context.Background())
	if got := queuedSubjects(t); len(got) != 1 {
		t.Fatalf("queued %v, want the retry to go through", got)
	}
}

// A rule edited while it is evaluated has its cooldown reset for the new
// condition. An alert for the old one must neither go out nor use that up.
func TestPolledRuleEditedDuringEvaluationKeepsItsCooldown(t *testing.T) {
	fixture := setupSLORuleDB(t, "error_rate_threshold", `{}`, 60)
	evaluations := 0
	stubPolledEvaluator(t, "error_rate_threshold", func(context.Context, *models.NotificationRule, uuid.UUID) (*EvalResult, error) {
		evaluations++
		if evaluations == 1 {
			if _, err := db.DB.Exec("UPDATE notification_rules SET updated_at = ? WHERE id = ?", time.Now().UTC().Add(time.Second), fixture.Rule.Id); err != nil {
				t.Fatal(err)
			}
			return &EvalResult{Fired: true, Message: Message{Subject: "old condition"}}, nil
		}
		return &EvalResult{Fired: true, Message: Message{Subject: "new condition"}}, nil
	})

	evaluatePolledRules(context.Background())
	if got := queuedSubjects(t); len(got) != 0 {
		t.Fatalf("queued %v for a condition that was edited away, want nothing", got)
	}
	evaluatePolledRules(context.Background())
	if got := queuedSubjects(t); !slices.Equal(got, []string{"new condition"}) {
		t.Fatalf("queued %v, want the alert for the new condition", got)
	}
}

// A channel can become an escalation channel after the rules were read. The
// page it opens must still wake the pager and appear in the history.
func TestPolledRuleUsesTheChannelAsItIsWhenSending(t *testing.T) {
	fixture := setupSLORuleDB(t, "error_rate_threshold", `{}`, 60)
	stubPolledEvaluator(t, "error_rate_threshold", func(context.Context, *models.NotificationRule, uuid.UUID) (*EvalResult, error) {
		if _, err := db.DB.Exec("UPDATE notification_channels SET channel_type = 'escalation', name = 'On-call' WHERE id = ?", fixture.Rule.ChannelId); err != nil {
			t.Fatal(err)
		}
		return &EvalResult{Fired: true, Message: Message{Subject: "errors"}}, nil
	})
	previousPager, previousWake := rulePager, wakeRulePager
	t.Cleanup(func() { rulePager, wakeRulePager = previousPager, previousWake })
	woken := 0
	rulePager = func(*sql.Tx, json.RawMessage, *models.NotificationRuleWithChannel, Message) (bool, error) {
		return true, nil
	}
	wakeRulePager = func() { woken++ }

	evaluatePolledRules(context.Background())
	if woken != 1 {
		t.Fatalf("the pager was woken %d times, want 1", woken)
	}
	rows, _, err := telemetry.FiredNotificationRepository.FindByProject(context.Background(), fixture.ProjectId, 1, 10, "", nil, nil)
	if err != nil {
		t.Fatal(err)
	}
	if len(rows) != 1 || rows[0].Status != "sent" || rows[0].ChannelType != "escalation" || rows[0].ChannelName != "On-call" {
		t.Fatalf("history = %+v, want the page on the escalation channel", rows)
	}
}

// An SLO that recovers and breaches again within the cooldown stays quiet on
// the instance that did not send the first alert, and is not left firing.
func TestSLORuleCooldownHoldsAcrossInstances(t *testing.T) {
	fixture := setupSLORuleDB(t, "slo_burn_rate", `{"sloId":1,"longWindowMinutes":60,"shortWindowMinutes":5,"burnRateThreshold":6}`, 60)
	seedBuckets(t, fixture, 60, 90, 100)
	evaluatePolledRules(context.Background())
	seedBuckets(t, fixture, 5, 100, 100)
	evaluatePolledRules(context.Background())
	if got := len(outboxRows(t)); got != 2 {
		t.Fatalf("%d notifications, want the alert and its recovery", got)
	}

	seedBuckets(t, fixture, 60, 90, 100)
	evaluateOnOtherInstance(t, fixture.Rule.Id)
	if got := len(outboxRows(t)); got != 2 {
		t.Fatalf("%d notifications, want no second alert within the cooldown", got)
	}
	if ruleState(t, fixture.Rule.Id) {
		t.Fatal("a rule whose alert was held back must not stay firing")
	}
}
