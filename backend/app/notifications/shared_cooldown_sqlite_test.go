//go:build !transactional_pg && !telemetry_ch && !telemetry_duckdb

package notifications

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/hooks"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
)

// forgetLocalDedup leaves an instance with no memory of its own, which is what
// a second instance (or a restarted one) starts from.
func forgetLocalDedup(t *testing.T) {
	t.Helper()
	forget := func() {
		dedup.mu.Lock()
		dedup.seen = make(map[string]time.Time)
		dedup.mu.Unlock()
	}
	forget()
	t.Cleanup(forget)
}

func inTx[T any](t *testing.T, fn func(tx *sql.Tx) (T, error)) T {
	t.Helper()
	result, err := db.ExecuteTransaction(fn)
	if err != nil {
		t.Fatal(err)
	}
	return result
}

func storedCooldown(t *testing.T, ruleId int) *models.NotificationRuleCooldown {
	t.Helper()
	return inTx(t, func(tx *sql.Tx) (*models.NotificationRuleCooldown, error) {
		return transactional.NotificationRuleCooldownRepository.FindForRule(tx, ruleId)
	})
}

func setCooldown(t *testing.T, ruleId int, firedAt time.Time) {
	t.Helper()
	inTx(t, func(tx *sql.Tx) (bool, error) {
		claimed, _, err := transactional.NotificationRuleCooldownRepository.Claim(tx, ruleId, "", 0, firedAt)
		return claimed, err
	})
}

// ageCooldowns moves every stored cooldown into the past.
func ageCooldowns(t *testing.T, by time.Duration) {
	t.Helper()
	inTx(t, func(tx *sql.Tx) (struct{}, error) {
		_, err := tx.Exec("UPDATE notification_rule_cooldowns SET last_fired_at = ?", time.Now().UTC().Add(-by))
		return struct{}{}, err
	})
}

func setRule(t *testing.T, fixture *dispatchFixture, ruleType, config string) {
	t.Helper()
	inTx(t, func(tx *sql.Tx) (struct{}, error) {
		_, err := tx.Exec("UPDATE notification_rules SET rule_type = ?, config = ? WHERE id = ?", ruleType, []byte(config), fixture.Rule.Id)
		return struct{}{}, err
	})
	fixture.Rule.RuleType, fixture.Rule.Config = ruleType, []byte(config)
}

// stubPolledRule makes the fixture's rule a polled one that always breaches.
func stubPolledRule(t *testing.T, fixture *dispatchFixture) *int {
	t.Helper()
	const ruleType = "error_rate_threshold"
	setRule(t, fixture, ruleType, "{}")
	evaluations := 0
	previous := polledEvaluators[ruleType]
	polledEvaluators[ruleType] = func(context.Context, *models.NotificationRule, uuid.UUID) (*EvalResult, error) {
		evaluations++
		return &EvalResult{Fired: true, Message: Message{Subject: "error rate"}}, nil
	}
	t.Cleanup(func() { polledEvaluators[ruleType] = previous })
	return &evaluations
}

func TestPolledRuleAlertsOncePerCooldownOverAllInstances(t *testing.T) {
	fixture := setupDispatchDB(t)
	evaluations := stubPolledRule(t, fixture)
	ctx := context.Background()

	evaluatePolledRules(ctx)
	evaluatePolledRules(ctx)
	if got := len(outboxRows(t)); got != 1 || *evaluations != 1 {
		t.Fatalf("a second instance queued or evaluated during the cooldown: %d deliveries, %d evaluations", got, *evaluations)
	}

	ageCooldowns(t, 16*time.Minute)
	evaluatePolledRules(ctx)
	evaluatePolledRules(ctx)
	if got := len(outboxRows(t)); got != 2 {
		t.Fatalf("the next cooldown window sends one more alert, got %d deliveries", got)
	}
}

// Both instances evaluated before either alerted, so only the claim is left to
// tell them apart.
func TestLostClaimSendsNothingAndLeavesNoTrace(t *testing.T) {
	fixture := setupDispatchDB(t)
	ctx := context.Background()
	alert := []Message{{Subject: "error rate"}}

	if !dispatch(ctx, fixture.Rule, alert, claimCooldown(fixture.Rule, "", nil)) {
		t.Fatal("the first instance should alert")
	}
	before := storedCooldown(t, fixture.Rule.Id).LastFiredAt
	if dispatch(ctx, fixture.Rule, alert, claimCooldown(fixture.Rule, "", nil)) {
		t.Fatal("the second instance should be held back")
	}
	if got := len(outboxRows(t)); got != 1 {
		t.Fatalf("expected 1 delivery, got %d", got)
	}
	if after := storedCooldown(t, fixture.Rule.Id).LastFiredAt; !after.Equal(before) {
		t.Fatalf("a lost claim moved the cooldown from %s to %s", before, after)
	}
}

func TestFailedDispatchReleasesTheClaimAndEarlierMessages(t *testing.T) {
	fixture := setupDispatchDB(t)
	setRule(t, fixture, "impact_score_high", "{}")
	calls := 0
	previous := rulePager
	rulePager = func(tx *sql.Tx, _ json.RawMessage, _ *models.NotificationRuleWithChannel, _ Message) (bool, error) {
		calls++
		if calls == 2 {
			return false, errors.New("policy is gone")
		}
		_, err := tx.Exec("UPDATE notification_rules SET name = 'written by the first page'")
		return true, err
	}
	t.Cleanup(func() { rulePager = previous })
	inTx(t, func(tx *sql.Tx) (struct{}, error) {
		fixture.Channel.ChannelType = "escalation"
		return struct{}{}, transactional.NotificationChannelRepository.Update(tx, fixture.Channel)
	})

	if dispatch(context.Background(), fixture.Rule, []Message{{Subject: "a"}, {Subject: "b"}}, claimCooldown(fixture.Rule, "", nil)) {
		t.Fatal("dispatch should fail with its second message")
	}
	if storedCooldown(t, fixture.Rule.Id) != nil {
		t.Error("a failed dispatch must not start the cooldown")
	}
	rule := inTx(t, func(tx *sql.Tx) (*models.NotificationRule, error) {
		return transactional.NotificationRuleRepository.FindById(tx, fixture.Rule.Id)
	})
	if rule.Name != "New errors" {
		t.Error("the first message was committed without the second")
	}
}

// A resolved page no longer absorbs a repeat, so the cooldown has to.
func TestEscalationRuleOpensNoSecondPageDuringTheCooldown(t *testing.T) {
	fixture := setupDispatchDB(t)
	opened := 0
	previous := rulePager
	rulePager = func(*sql.Tx, json.RawMessage, *models.NotificationRuleWithChannel, Message) (bool, error) {
		opened++
		return true, nil
	}
	t.Cleanup(func() { rulePager = previous })
	inTx(t, func(tx *sql.Tx) (struct{}, error) {
		fixture.Channel.ChannelType = "escalation"
		return struct{}{}, transactional.NotificationChannelRepository.Update(tx, fixture.Channel)
	})
	for range 2 {
		dispatch(context.Background(), fixture.Rule, []Message{{Subject: "s"}}, claimCooldown(fixture.Rule, "", nil))
	}
	if opened != 1 || len(outboxRows(t)) != 0 {
		t.Fatalf("expected one page and no delivery, got %d pages", opened)
	}
}

func TestDisabledRuleIsNotDispatched(t *testing.T) {
	fixture := setupDispatchDB(t)
	inTx(t, func(tx *sql.Tx) (struct{}, error) {
		return struct{}{}, transactional.NotificationRuleRepository.UpdateEnabled(tx, fixture.Rule.Id, false)
	})
	if dispatch(context.Background(), fixture.Rule, []Message{{Subject: "s"}}) || len(outboxRows(t)) != 0 {
		t.Fatal("a rule disabled since it was loaded must not alert")
	}
}

func seedErrors(t *testing.T, projectId uuid.UUID, hashes ...string) hooks.ReportEvent {
	t.Helper()
	event := hooks.ReportEvent{ProjectId: projectId, ExceptionHashes: hashes}
	for _, hash := range hashes {
		event.Exceptions = append(event.Exceptions, models.ExceptionStackTrace{
			Id: uuid.New(), ProjectId: projectId, ExceptionHash: hash, StackTrace: "RuntimeError: " + hash, RecordedAt: time.Now().UTC(),
		})
		if _, err := db.TelemetryDB.Exec("INSERT INTO archived_exceptions (project_id, exception_hash, archived_at) VALUES (?, ?, ?)", projectId.String(), hash, time.Now().UTC().Format(time.RFC3339Nano)); err != nil {
			t.Fatal(err)
		}
	}
	return event
}

func TestIngestRulesAlertOncePerErrorOverAllInstances(t *testing.T) {
	for _, ruleType := range []string{"new_error", "error_regression"} {
		t.Run(ruleType, func(t *testing.T) {
			fixture := setupDispatchDB(t)
			setRule(t, fixture, ruleType, "{}")
			event := seedErrors(t, fixture.Rule.ProjectId, "aaaaaaaaaaaaaaaa", "bbbbbbbbbbbbbbbb")

			evaluateEventRules(event)
			if got := len(outboxRows(t)); got != 2 {
				t.Fatalf("two errors are two alerts, got %d", got)
			}
			forgetLocalDedup(t)
			evaluateEventRules(event)
			if got := len(outboxRows(t)); got != 2 {
				t.Fatalf("a second instance alerted about the same errors: %d deliveries", got)
			}
			forgetLocalDedup(t)
			ageCooldowns(t, 16*time.Minute)
			evaluateEventRules(event)
			if got := len(outboxRows(t)); got != 4 {
				t.Fatalf("both errors alert again after the cooldown, got %d deliveries", got)
			}
		})
	}
}

// The instance that lost must be ready when the cooldown ends, not a whole
// cooldown after it lost.
func TestLostEventClaimKeepsTheOriginalCooldown(t *testing.T) {
	fixture := setupDispatchDB(t)
	ctx := context.Background()
	key := errorDedupKey(fixture.Rule.Id, "aaaaaaaaaaaaaaaa")
	dispatchEvent(ctx, fixture.Rule, key, Message{Subject: "s"})
	ageCooldowns(t, 14*time.Minute)
	forgetLocalDedup(t)

	dispatchEvent(ctx, fixture.Rule, key, Message{Subject: "s"})
	if got := len(outboxRows(t)); got != 1 {
		t.Fatalf("expected the claim to be lost, got %d deliveries", got)
	}
	if !dedup.isDuplicate(key, 15*time.Minute) {
		t.Error("the instance should remember the running cooldown")
	}
	if dedup.isDuplicate(key, 13*time.Minute) {
		t.Error("the cooldown restarted when the claim was lost")
	}
}

func TestEventClaimAcceptsAnyClientToken(t *testing.T) {
	fixture := setupDispatchDB(t)
	for i, name := range []string{strings.Repeat("conversation", 1000), "bad \xff utf-8 \x00"} {
		dispatchEvent(context.Background(), fixture.Rule, aiConversationCostDedupKey(fixture.Rule.Id, name), Message{Subject: "s"})
		if got := len(outboxRows(t)); got != i+1 {
			t.Fatalf("token %d: got %d deliveries", i, got)
		}
	}
}

func setImpact(projectId uuid.UUID, endpoints ...string) {
	var data []impactEndpointData
	for _, name := range endpoints {
		data = append(data, impactEndpointData{endpoint: name, impact: 0.6, totalCount: 100, bad: 40})
	}
	impactCacheMu.Lock()
	impactCache[fmt.Sprintf("%s:50", projectId)] = cachedImpact{endpoints: data, computedAt: time.Now()}
	impactCacheMu.Unlock()
}

func TestImpactRuleReportsEachCrossingOnceOverAllInstances(t *testing.T) {
	fixture := setupDispatchDB(t)
	setRule(t, fixture, "impact_score_high", "{}")
	projectId := fixture.Rule.ProjectId
	ctx := context.Background()
	expect := func(step string, want int) {
		t.Helper()
		if got := queuedSubjects(t); len(got) != want {
			t.Fatalf("%s: got %d alerts, want %d: %q", step, len(got), want, got)
		}
	}

	setImpact(projectId, "GET /old")
	evaluatePolledRules(ctx)
	expect("the first evaluation is the baseline", 0)

	setImpact(projectId, "GET /old", "GET /a", "GET /b")
	evaluatePolledRules(ctx)
	expect("every endpoint that crossed is reported", 2)
	evaluatePolledRules(ctx)
	expect("not again by a second instance", 2)

	setImpact(projectId, "GET /old", "GET /a", "GET /b", "GET /c")
	evaluatePolledRules(ctx)
	expect("a crossing during the cooldown waits", 2)
	ageCooldowns(t, 16*time.Minute)
	evaluatePolledRules(ctx)
	expect("and is the only one reported after it", 3)

	ageCooldowns(t, 16*time.Minute)
	setImpact(projectId, "GET /old")
	evaluatePolledRules(ctx)
	expect("leaving the level is quiet", 3)
	setImpact(projectId, "GET /old", "GET /a")
	evaluatePolledRules(ctx)
	expect("coming back is a new crossing", 4)
}

func TestImpactCrossingSurvivesALostClaim(t *testing.T) {
	fixture := setupDispatchDB(t)
	setRule(t, fixture, "impact_score_high", "{}")
	ctx := context.Background()
	rule := &models.NotificationRule{Id: fixture.Rule.Id, ProjectId: fixture.Rule.ProjectId, Config: []byte("{}")}
	evaluate := func() *EvalResult {
		t.Helper()
		result, err := evaluateImpactScoreHigh(ctx, rule, rule.ProjectId)
		if err != nil {
			t.Fatal(err)
		}
		return result
	}
	setImpact(rule.ProjectId)
	evaluate()
	setImpact(rule.ProjectId, "GET /a")
	first, second := evaluate(), evaluate()
	if !first.Fired || !second.Fired {
		t.Fatal("nothing was sent yet, so both instances see the crossing")
	}

	setCooldown(t, rule.Id, time.Now())
	if dispatch(ctx, fixture.Rule, first.Messages, claimCooldown(fixture.Rule, "", nil), first.guard) {
		t.Fatal("the cooldown should hold the alert back")
	}
	if !evaluate().Fired {
		t.Fatal("a crossing that was not sent must stay unreported")
	}

	ageCooldowns(t, 16*time.Minute)
	if !dispatch(ctx, fixture.Rule, first.Messages, claimCooldown(fixture.Rule, "", nil), first.guard) {
		t.Fatal("the crossing should be sent after the cooldown")
	}
	ageCooldowns(t, 16*time.Minute)
	if dispatch(ctx, fixture.Rule, second.Messages, claimCooldown(fixture.Rule, "", nil), second.guard) {
		t.Fatal("the other instance's result is out of date and must not be sent")
	}
	if last := storedCooldown(t, rule.Id).LastFiredAt; time.Since(last) < 15*time.Minute {
		t.Fatal("an alert that was not sent started a cooldown")
	}
}

func TestSLOCooldownHoldsWhenAnotherInstanceAlerted(t *testing.T) {
	fixture := setupSLORuleDB(t, "slo_burn_rate", `{"sloId":1,"longWindowMinutes":60,"shortWindowMinutes":5,"burnRateThreshold":6}`, 15)
	ctx := context.Background()
	for _, good := range []int64{90, 100, 90} {
		seedBuckets(t, fixture, 60, good, 100)
		evaluatePolledRules(ctx)
	}
	if ruleState(t, fixture.Rule.Id) {
		t.Fatal("a second burn within the cooldown must wait")
	}
	if got := len(outboxRows(t)); got != 2 {
		t.Fatalf("expected the alert and its recovery, got %d deliveries", got)
	}
	ageCooldowns(t, 16*time.Minute)
	evaluatePolledRules(ctx)
	if !ruleState(t, fixture.Rule.Id) || len(outboxRows(t)) != 3 {
		t.Fatal("the burn alerts once the cooldown is over")
	}
}

func TestUpgradeSeedsCooldownsFromTheOutbox(t *testing.T) {
	fixture := setupDispatchDB(t)
	dispatch(context.Background(), fixture.Rule, []Message{{Subject: "s"}})
	seed, err := os.ReadFile("../migrations/sqlite/0105_seed_notification_rule_cooldowns.up.sql")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := db.DB.Exec(string(seed)); err != nil {
		t.Fatal(err)
	}
	if !storedCooldown(t, fixture.Rule.Id).CoolingDown(15*time.Minute, time.Now()) {
		t.Fatal("a rule that alerted before the upgrade must still be cooling down after it")
	}
}

func TestPruneTokensKeepsWhatARuleStillWaitsOn(t *testing.T) {
	fixture := setupDispatchDB(t)
	repo := transactional.NotificationRuleCooldownRepository
	now := time.Now().UTC()
	inTx(t, func(tx *sql.Tx) (struct{}, error) {
		for token, age := range map[string]time.Duration{"": 90 * 24 * time.Hour, "recent": 20 * time.Hour, "old": 50 * time.Hour} {
			if _, _, err := repo.Claim(tx, fixture.Rule.Id, token, 0, now.Add(-age)); err != nil {
				return struct{}{}, err
			}
		}
		return struct{}{}, nil
	})
	prune := func() int64 {
		return inTx(t, func(tx *sql.Tx) (int64, error) { return repo.PruneTokens(tx, now) })
	}
	inTx(t, func(tx *sql.Tx) (struct{}, error) {
		_, err := tx.Exec("UPDATE notification_rules SET cooldown_minutes = ?", 60*72)
		return struct{}{}, err
	})
	if got := prune(); got != 0 {
		t.Fatalf("a 72 hour cooldown still needs every row, pruned %d", got)
	}
	inTx(t, func(tx *sql.Tx) (struct{}, error) {
		_, err := tx.Exec("UPDATE notification_rules SET cooldown_minutes = 15")
		return struct{}{}, err
	})
	if got := prune(); got != 1 {
		t.Fatalf("only the old token should go, pruned %d", got)
	}
	if storedCooldown(t, fixture.Rule.Id) == nil {
		t.Fatal("the rule-wide cooldown must stay")
	}
}
