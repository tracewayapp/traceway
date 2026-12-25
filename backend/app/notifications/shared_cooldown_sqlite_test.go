//go:build !transactional_pg && !telemetry_ch && !telemetry_duckdb

package notifications

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"math"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/hooks"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
)

// The cases share one database, because migrating a new one takes seconds under
// the race detector.
func TestSharedCooldown(t *testing.T) {
	fixture := setupDispatchDB(t)
	for _, tc := range []struct {
		name string
		run  func(t *testing.T, fixture *dispatchFixture)
	}{
		{"PolledRuleAlertsOncePerCooldownOverAllInstances", testPolledRuleAlertsOncePerCooldownOverAllInstances},
		{"LostClaimSendsNothingAndLeavesNoTrace", testLostClaimSendsNothingAndLeavesNoTrace},
		{"FailedDispatchReleasesTheClaimAndEarlierMessages", testFailedDispatchReleasesTheClaimAndEarlierMessages},
		{"EscalationRuleOpensNoSecondPageDuringTheCooldown", testEscalationRuleOpensNoSecondPageDuringTheCooldown},
		{"PolledAlertIsHeldBackWhenItsRuleChangedMeanwhile", testPolledAlertIsHeldBackWhenItsRuleChangedMeanwhile},
		{"DisabledRuleIsNotDispatched", testDisabledRuleIsNotDispatched},
		{"IngestRulesAlertOncePerErrorOverAllInstances", testIngestRulesAlertOncePerErrorOverAllInstances},
		{"LostEventClaimKeepsTheOriginalCooldown", testLostEventClaimKeepsTheOriginalCooldown},
		{"EventClaimAcceptsAnyClientToken", testEventClaimAcceptsAnyClientToken},
		{"ImpactRuleReportsEachCrossingOnceOverAllInstances", testImpactRuleReportsEachCrossingOnceOverAllInstances},
		{"SwapNeedsTheRowItLoaded", testSwapNeedsTheRowItLoaded},
		{"ImpactBaselineOfAnEditedConditionIsNotStored", testImpactBaselineOfAnEditedConditionIsNotStored},
		{"ImpactRuleDoesNotJudgeByAScanOlderThanItsState", testImpactRuleDoesNotJudgeByAScanOlderThanItsState},
		{"ImpactCrossingSurvivesALostClaim", testImpactCrossingSurvivesALostClaim},
		{"UpgradeSeedsCooldownsFromTheOutbox", testUpgradeSeedsCooldownsFromTheOutbox},
		{"PruneTokensFollowsEachRulesOwnCooldown", testPruneTokensFollowsEachRulesOwnCooldown},
		{"CooldownPastWhatADurationHoldsStillHolds", testCooldownPastWhatADurationHoldsStillHolds},
	} {
		t.Run(tc.name, func(t *testing.T) {
			fixture.reset(t)
			tc.run(t, fixture)
		})
	}
}

// reset puts the database back to what setupDispatchDB made.
func (f *dispatchFixture) reset(t *testing.T) {
	t.Helper()
	ClearRuleState(f.Rule.Id)
	impactCacheMu.Lock()
	clear(impactCache)
	impactCacheMu.Unlock()
	for _, table := range []string{"endpoints_v2", "archived_exceptions"} {
		if _, err := db.TelemetryDB.Exec("DELETE FROM " + table); err != nil {
			t.Fatal(err)
		}
	}
	f.Channel.ChannelType = "slack"
	f.Rule.CooldownMinutes = 15
	inTx(t, func(tx *sql.Tx) (struct{}, error) {
		for _, table := range []string{"notification_rule_cooldowns", "notification_rule_states", "notification_outbox"} {
			if _, err := tx.Exec("DELETE FROM " + table); err != nil {
				return struct{}{}, err
			}
		}
		if _, err := tx.Exec("DELETE FROM notification_rules WHERE id <> ?", f.Rule.Id); err != nil {
			return struct{}{}, err
		}
		if _, err := tx.Exec("UPDATE notification_rules SET name = ?, enabled = 1, snoozed_until = NULL, cooldown_minutes = 15", f.Rule.Name); err != nil {
			return struct{}{}, err
		}
		return struct{}{}, transactional.NotificationChannelRepository.Update(tx, f.Channel)
	})
	setRule(t, f, "new_error", "{}")
}

func storedCooldown(t *testing.T, ruleId int) *time.Time {
	t.Helper()
	return inTx(t, func(tx *sql.Tx) (*time.Time, error) {
		return transactional.NotificationRuleCooldownRepository.LastFired(tx, ruleId)
	})
}

func setCooldown(t *testing.T, ruleId int, firedAt time.Time) {
	t.Helper()
	inTx(t, func(tx *sql.Tx) (*models.NotificationRuleCooldown, error) {
		return transactional.NotificationRuleCooldownRepository.Claim(tx, ruleId, "", 0, firedAt)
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

func loadRule(t *testing.T, ruleId int) *models.NotificationRule {
	t.Helper()
	return inTx(t, func(tx *sql.Tx) (*models.NotificationRule, error) {
		return transactional.NotificationRuleRepository.FindById(tx, ruleId)
	})
}

func useEscalationChannel(t *testing.T, fixture *dispatchFixture) {
	t.Helper()
	inTx(t, func(tx *sql.Tx) (struct{}, error) {
		fixture.Channel.ChannelType = "escalation"
		return struct{}{}, transactional.NotificationChannelRepository.Update(tx, fixture.Channel)
	})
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

func testPolledRuleAlertsOncePerCooldownOverAllInstances(t *testing.T, fixture *dispatchFixture) {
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
func testLostClaimSendsNothingAndLeavesNoTrace(t *testing.T, fixture *dispatchFixture) {
	ctx := context.Background()
	alert := []Message{{Subject: "error rate"}}

	if !dispatch(ctx, fixture.Rule, alert, claimCooldown(fixture.Rule, "")) {
		t.Fatal("the first instance should alert")
	}
	before := *storedCooldown(t, fixture.Rule.Id)
	if dispatch(ctx, fixture.Rule, alert, claimCooldown(fixture.Rule, "")) {
		t.Fatal("the second instance should be held back")
	}
	if got := len(outboxRows(t)); got != 1 {
		t.Fatalf("expected 1 delivery, got %d", got)
	}
	if after := *storedCooldown(t, fixture.Rule.Id); !after.Equal(before) {
		t.Fatalf("a lost claim moved the cooldown from %s to %s", before, after)
	}
}

func testFailedDispatchReleasesTheClaimAndEarlierMessages(t *testing.T, fixture *dispatchFixture) {
	setRule(t, fixture, "impact_score_high", "{}")
	useEscalationChannel(t, fixture)
	calls := 0
	stubRulePager(t, func(tx *sql.Tx, _ *models.NotificationRuleWithChannel, _ Message) (bool, error) {
		calls++
		if calls == 2 {
			return false, errors.New("policy is gone")
		}
		_, err := tx.Exec("UPDATE notification_rules SET name = 'written by the first page'")
		return true, err
	})

	if dispatch(context.Background(), fixture.Rule, []Message{{Subject: "a"}, {Subject: "b"}}, claimCooldown(fixture.Rule, "")) {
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
func testEscalationRuleOpensNoSecondPageDuringTheCooldown(t *testing.T, fixture *dispatchFixture) {
	useEscalationChannel(t, fixture)
	opened := 0
	stubRulePager(t, func(*sql.Tx, *models.NotificationRuleWithChannel, Message) (bool, error) {
		opened++
		return true, nil
	})
	for range 2 {
		dispatch(context.Background(), fixture.Rule, []Message{{Subject: "s"}}, claimCooldown(fixture.Rule, ""))
	}
	if opened != 1 || len(outboxRows(t)) != 0 {
		t.Fatalf("expected one page and no delivery, got %d pages", opened)
	}
}

func testPolledAlertIsHeldBackWhenItsRuleChangedMeanwhile(t *testing.T, fixture *dispatchFixture) {
	stubPolledRule(t, fixture)
	evaluate := polledEvaluators["error_rate_threshold"]
	polledEvaluators["error_rate_threshold"] = func(ctx context.Context, rule *models.NotificationRule, projectId uuid.UUID) (*EvalResult, error) {
		snoozedUntil := time.Now().Add(time.Hour)
		inTx(t, func(tx *sql.Tx) (struct{}, error) {
			return struct{}{}, transactional.NotificationRuleRepository.UpdateSnoozedUntil(tx, rule.Id, &snoozedUntil)
		})
		return evaluate(ctx, rule, projectId)
	}

	evaluatePolledRules(context.Background())
	if len(outboxRows(t)) != 0 {
		t.Error("a rule snoozed during its evaluation still alerted")
	}
	if storedCooldown(t, fixture.Rule.Id) != nil {
		t.Error("an alert that was held back started the cooldown")
	}
}

func testDisabledRuleIsNotDispatched(t *testing.T, fixture *dispatchFixture) {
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
	}
	if err := telemetry.ExceptionStackTraceRepository.ArchiveByHashes(context.Background(), projectId, hashes); err != nil {
		t.Fatal(err)
	}
	return event
}

func testIngestRulesAlertOncePerErrorOverAllInstances(t *testing.T, fixture *dispatchFixture) {
	for _, ruleType := range []string{"new_error", "error_regression"} {
		t.Run(ruleType, func(t *testing.T) {
			fixture.reset(t)
			setRule(t, fixture, ruleType, "{}")
			event := seedErrors(t, fixture.Rule.ProjectId, "aaaaaaaaaaaaaaaa", "bbbbbbbbbbbbbbbb")

			evaluateEventRules(event)
			if got := len(outboxRows(t)); got != 2 {
				t.Fatalf("two errors are two alerts, got %d", got)
			}
			ClearRuleState(fixture.Rule.Id)
			evaluateEventRules(event)
			if got := len(outboxRows(t)); got != 2 {
				t.Fatalf("a second instance alerted about the same errors: %d deliveries", got)
			}
			ClearRuleState(fixture.Rule.Id)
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
func testLostEventClaimKeepsTheOriginalCooldown(t *testing.T, fixture *dispatchFixture) {
	ctx := context.Background()
	key := errorDedupKey(fixture.Rule.Id, "aaaaaaaaaaaaaaaa")
	dispatchEvent(ctx, fixture.Rule, key, Message{Subject: "s"})
	ageCooldowns(t, 14*time.Minute)
	ClearRuleState(fixture.Rule.Id)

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

func testEventClaimAcceptsAnyClientToken(t *testing.T, fixture *dispatchFixture) {
	for i, name := range []string{strings.Repeat("conversation", 1000), "bad \xff utf-8 \x00"} {
		dispatchEvent(context.Background(), fixture.Rule, aiConversationCostDedupKey(fixture.Rule.Id, name), Message{Subject: "s"})
		if got := len(outboxRows(t)); got != i+1 {
			t.Fatalf("token %d: got %d deliveries", i, got)
		}
	}
}

// setImpact fixes what the next scan of the project finds.
func setImpact(projectId uuid.UUID, endpoints ...string) {
	setImpactScannedAt(projectId, time.Now().Add(time.Minute), endpoints...)
}

func setImpactScannedAt(projectId uuid.UUID, at time.Time, endpoints ...string) {
	var data []impactEndpointData
	for _, name := range endpoints {
		data = append(data, impactEndpointData{endpoint: name, impact: 0.6, totalCount: 100, bad: 40})
	}
	impactCacheMu.Lock()
	impactCache[fmt.Sprintf("%s:50", projectId)] = cachedImpact{endpoints: data, computedAt: at}
	impactCacheMu.Unlock()
}

func testImpactRuleReportsEachCrossingOnceOverAllInstances(t *testing.T, fixture *dispatchFixture) {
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

// A write that was held up can find the detail back at the value it started
// from, with other changes in between.
func testSwapNeedsTheRowItLoaded(t *testing.T, fixture *dispatchFixture) {
	ctx := context.Background()
	swap := func(from models.NotificationRuleState, next string) bool {
		t.Helper()
		return inTx(t, swapRuleDetail(fixture.Rule.Id, from, next))
	}
	load := func() models.NotificationRuleState {
		t.Helper()
		state, err := loadRuleState(ctx, fixture.Rule.Id)
		if err != nil {
			t.Fatal(err)
		}
		return state
	}
	none := load()
	if !swap(none, "a") || swap(none, "a") {
		t.Fatal("only the first write may create the state")
	}
	delayed := load()
	if !swap(delayed, "b") || !swap(load(), "a") {
		t.Fatal("a swap from the current state should apply")
	}
	if swap(delayed, "c") {
		t.Fatal("the detail is the same again, but the row is not the one that was loaded")
	}
}

// The edit reset what the rule remembers, so the first scan of the new condition
// has to find no baseline, not one that the old condition left behind.
func testImpactBaselineOfAnEditedConditionIsNotStored(t *testing.T, fixture *dispatchFixture) {
	setRule(t, fixture, "impact_score_high", `{"minRequests":100}`)
	projectId := fixture.Rule.ProjectId
	ctx := context.Background()
	outdated := loadRule(t, fixture.Rule.Id)
	setRule(t, fixture, "impact_score_high", `{"minRequests":50}`)
	inTx(t, func(tx *sql.Tx) (struct{}, error) {
		return struct{}{}, transactional.NotificationRuleRepository.UpdateEnabled(tx, fixture.Rule.Id, true)
	})
	impactCacheMu.Lock()
	impactCache[fmt.Sprintf("%s:100", projectId)] = cachedImpact{computedAt: time.Now().Add(time.Minute)}
	impactCacheMu.Unlock()
	setImpact(projectId, "GET /quiet")

	if _, err := evaluateImpactScoreHigh(ctx, outdated, projectId); err != nil {
		t.Fatal(err)
	}
	evaluatePolledRules(ctx)
	if got := queuedSubjects(t); len(got) != 0 {
		t.Fatalf("the first scan of the new condition alerted: %q", got)
	}
	setImpact(projectId, "GET /quiet", "GET /a")
	evaluatePolledRules(ctx)
	if got := queuedSubjects(t); len(got) != 1 {
		t.Fatalf("a crossing after it should alert, got %q", got)
	}
}

// The impact rules of a project share a scan for up to 30 seconds, in which
// another instance may have reported what the scan does not show yet.
func testImpactRuleDoesNotJudgeByAScanOlderThanItsState(t *testing.T, fixture *dispatchFixture) {
	setRule(t, fixture, "impact_score_high", "{}")
	projectId := fixture.Rule.ProjectId
	ctx := context.Background()
	fail := func(endpoint string) {
		t.Helper()
		for range 60 {
			if _, err := db.TelemetryDB.Exec("INSERT INTO endpoints_v2 (id, project_id, endpoint, duration, recorded_at, status_code) VALUES (?, ?, ?, 1000000, ?, 500)",
				uuid.NewString(), projectId.String(), endpoint, time.Now().UTC().Format(time.RFC3339Nano)); err != nil {
				t.Fatal(err)
			}
		}
	}
	fail("GET /old")
	evaluatePolledRules(ctx)
	staleScan := time.Now()
	fail("GET /b")
	evaluatePolledRules(ctx)
	if got := queuedSubjects(t); len(got) != 1 {
		t.Fatalf("expected the crossing of GET /b, got %q", got)
	}

	// Another instance loaded its rules before that alert and still has the scan.
	setImpactScannedAt(projectId, staleScan, "GET /old")
	rule := loadRule(t, fixture.Rule.Id)
	if _, err := evaluateImpactScoreHigh(ctx, rule, projectId); err != nil {
		t.Fatal(err)
	}
	ageCooldowns(t, 16*time.Minute)
	evaluatePolledRules(ctx)
	if got := queuedSubjects(t); len(got) != 1 {
		t.Fatalf("one crossing was reported %d times: %q", len(got), got)
	}
}

func testImpactCrossingSurvivesALostClaim(t *testing.T, fixture *dispatchFixture) {
	setRule(t, fixture, "impact_score_high", "{}")
	ctx := context.Background()
	rule := loadRule(t, fixture.Rule.Id)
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
	if dispatch(ctx, fixture.Rule, first.Messages, claimCooldown(fixture.Rule, ""), first.guard) {
		t.Fatal("the cooldown should hold the alert back")
	}
	if !evaluate().Fired {
		t.Fatal("a crossing that was not sent must stay unreported")
	}

	ageCooldowns(t, 16*time.Minute)
	if !dispatch(ctx, fixture.Rule, first.Messages, claimCooldown(fixture.Rule, ""), first.guard) {
		t.Fatal("the crossing should be sent after the cooldown")
	}
	ageCooldowns(t, 16*time.Minute)
	if dispatch(ctx, fixture.Rule, second.Messages, claimCooldown(fixture.Rule, ""), second.guard) {
		t.Fatal("the other instance's result is out of date and must not be sent")
	}
	if last := storedCooldown(t, rule.Id); time.Since(*last) < 15*time.Minute {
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

func testUpgradeSeedsCooldownsFromTheOutbox(t *testing.T, fixture *dispatchFixture) {
	dispatch(context.Background(), fixture.Rule, []Message{{Subject: "s"}})
	seed, err := os.ReadFile("../migrations/sqlite/0105_seed_notification_rule_cooldowns.up.sql")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := db.DB.Exec(string(seed)); err != nil {
		t.Fatal(err)
	}
	if !models.CoolingDown(storedCooldown(t, fixture.Rule.Id), 15*time.Minute, time.Now()) {
		t.Fatal("a rule that alerted before the upgrade must still be cooling down after it")
	}
}

func testPruneTokensFollowsEachRulesOwnCooldown(t *testing.T, fixture *dispatchFixture) {
	repo := transactional.NotificationRuleCooldownRepository
	now := time.Now().UTC()
	addRule := func(cooldownMinutes int) int {
		return inTx(t, func(tx *sql.Tx) (int, error) {
			id, err := transactional.NotificationRuleRepository.Create(tx, &models.NotificationRule{
				ProjectId: fixture.Rule.ProjectId, ChannelId: fixture.Channel.Id, Name: "r", RuleType: "new_error",
				Config: []byte("{}"), Enabled: true, CooldownMinutes: cooldownMinutes, CreatedAt: now, UpdatedAt: now,
			})
			if err != nil {
				return 0, err
			}
			for token, age := range map[string]time.Duration{"": 9000 * time.Hour, "20h": 20 * time.Hour, "50h": 50 * time.Hour, "100h": 100 * time.Hour} {
				if _, err := repo.Claim(tx, id, token, 0, now.Add(-age)); err != nil {
					return 0, err
				}
			}
			return id, nil
		})
	}
	left := func(ruleId int) (count int) {
		t.Helper()
		if err := db.DB.QueryRow("SELECT COUNT(*) FROM notification_rule_cooldowns WHERE rule_id = ? AND token_key <> ''", ruleId).Scan(&count); err != nil {
			t.Fatal(err)
		}
		return count
	}
	quarterHour, threeDays, never := addRule(15), addRule(72*60), addRule(math.MaxInt32)

	if pruned := inTx(t, func(tx *sql.Tx) (int64, error) { return repo.PruneTokens(tx, now) }); pruned != 3 {
		t.Errorf("pruned %d rows, want 3", pruned)
	}
	for _, tc := range []struct {
		name         string
		ruleId, want int
	}{
		{"a day is kept at least", quarterHour, 1},
		{"72 hours", threeDays, 2},
		{"a cooldown past what a duration holds", never, 3},
	} {
		if got := left(tc.ruleId); got != tc.want {
			t.Errorf("%s: %d tokens left, want %d", tc.name, got, tc.want)
		}
		if storedCooldown(t, tc.ruleId) == nil {
			t.Errorf("%s: the rule-wide cooldown must stay", tc.name)
		}
	}
}

func testCooldownPastWhatADurationHoldsStillHolds(t *testing.T, fixture *dispatchFixture) {
	fixture.Rule.CooldownMinutes = math.MaxInt32
	for i, want := range []bool{true, false} {
		if got := dispatch(context.Background(), fixture.Rule, []Message{{Subject: "s"}}, claimCooldown(fixture.Rule, "")); got != want {
			t.Errorf("alert %d: sent = %v, want %v", i, got, want)
		}
	}
}
