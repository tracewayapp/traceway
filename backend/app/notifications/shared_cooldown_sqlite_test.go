//go:build !transactional_pg && !telemetry_ch && !telemetry_duckdb

package notifications

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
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
		{"FailedDispatchReleasesTheClaimAndEarlierMessages", testFailedDispatchReleasesTheClaimAndEarlierMessages},
		{"EscalationRuleOpensNoSecondPageDuringTheCooldown", testEscalationRuleOpensNoSecondPageDuringTheCooldown},
		{"IngestRulesAlertOncePerErrorOverAllInstances", testIngestRulesAlertOncePerErrorOverAllInstances},
		{"LostEventClaimKeepsTheOriginalCooldown", testLostEventClaimKeepsTheOriginalCooldown},
		{"EventClaimAcceptsAnyClientToken", testEventClaimAcceptsAnyClientToken},
		{"ImpactRuleReportsEachCrossingOnceOverAllInstances", testImpactRuleReportsEachCrossingOnceOverAllInstances},
		{"SwapNeedsTheRowItLoaded", testSwapNeedsTheRowItLoaded},
		{"ImpactBaselineOfAnEditedConditionIsNotStored", testImpactBaselineOfAnEditedConditionIsNotStored},
		{"ImpactRuleDoesNotJudgeByAScanOlderThanItsState", testImpactRuleDoesNotJudgeByAScanOlderThanItsState},
		{"ImpactCrossingSurvivesALostClaim", testImpactCrossingSurvivesALostClaim},
		{"IngestAlertFollowsTheRuleAsItIsNow", testIngestAlertFollowsTheRuleAsItIsNow},
		{"ClaimDropsTheTokensThatAreOver", testClaimDropsTheTokensThatAreOver},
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

func storedCooldown(t *testing.T, ruleId int, token string) *models.NotificationCooldown {
	t.Helper()
	return inTx(t, func(tx *sql.Tx) (*models.NotificationCooldown, error) {
		return transactional.NotificationCooldownRepository.Find(tx, ruleId, token)
	})
}

// ageCooldowns moves every cooldown into the past, the stored ones and those
// this instance remembers.
func ageCooldowns(t *testing.T, by time.Duration) {
	t.Helper()
	if _, err := db.DB.Exec("UPDATE notification_rule_cooldowns SET last_fired_at = ?", time.Now().UTC().Add(-by)); err != nil {
		t.Fatal(err)
	}
	cooldowns.mu.Lock()
	clear(cooldowns.fired)
	cooldowns.mu.Unlock()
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

	if dispatchPolled(context.Background(), fixture.Rule, &EvalResult{Fired: true, Messages: []Message{{Subject: "a"}, {Subject: "b"}}}) {
		t.Fatal("dispatch should fail with its second message")
	}
	if storedCooldown(t, fixture.Rule.Id, "") != nil {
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
		dispatchPolled(context.Background(), fixture.Rule, &EvalResult{Fired: true, Messages: []Message{{Subject: "s"}}})
	}
	if opened != 1 || len(outboxRows(t)) != 0 {
		t.Fatalf("expected one page and no delivery, got %d pages", opened)
	}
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
	evaluateOnOtherInstance(t, fixture.Rule.Id)
	expect("not again by a second instance", 2)

	setImpact(projectId, "GET /old", "GET /a", "GET /b", "GET /c")
	evaluateOnOtherInstance(t, fixture.Rule.Id)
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
		return commitGuard(t, swapRuleDetail(fixture.Rule.Id, from, next))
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

	inTx(t, func(tx *sql.Tx) (bool, error) {
		return transactional.NotificationCooldownRepository.Claim(tx, rule.Id, "", 15*time.Minute, time.Now().UTC())
	})
	if dispatchPolled(ctx, fixture.Rule, first) {
		t.Fatal("the cooldown should hold the alert back")
	}
	if !evaluate().Fired {
		t.Fatal("a crossing that was not sent must stay unreported")
	}

	ageCooldowns(t, 16*time.Minute)
	if !dispatchPolled(ctx, fixture.Rule, first) {
		t.Fatal("the crossing should be sent after the cooldown")
	}
	ageCooldowns(t, 16*time.Minute)
	if dispatchPolled(ctx, fixture.Rule, second) {
		t.Fatal("the other instance's result is out of date and must not be sent")
	}
	if last := storedCooldown(t, rule.Id, ""); time.Since(last.LastFiredAt) < 15*time.Minute {
		t.Fatal("an alert that was not sent started a cooldown")
	}
}

// An upload is evaluated once, so an edit meanwhile must not lose its alert. It
// goes to the channel the rule has now. A snoozed rule stays quiet.
func testIngestAlertFollowsTheRuleAsItIsNow(t *testing.T, fixture *dispatchFixture) {
	exec := func(query string, args ...any) {
		t.Helper()
		if _, err := db.DB.Exec(query, args...); err != nil {
			t.Fatal(err)
		}
	}
	exec("UPDATE notification_rules SET config = ?", []byte(`{"ignorePatterns":["Timeout"]}`))
	exec("UPDATE notification_channels SET name = 'New channel'")
	dispatchEvent(context.Background(), fixture.Rule, errorDedupKey(fixture.Rule.Id, "aaaaaaaaaaaaaaaa"), Message{Subject: "s"})
	if rows := outboxRows(t); len(rows) != 1 || rows[0].ChannelName != "New channel" {
		t.Fatalf("queued %+v, want the alert on the current channel", rows)
	}

	exec("UPDATE notification_rules SET snoozed_until = ?", time.Now().UTC().Add(time.Hour))
	key := errorDedupKey(fixture.Rule.Id, "bbbbbbbbbbbbbbbb")
	dispatchEvent(context.Background(), fixture.Rule, key, Message{Subject: "s"})
	if len(outboxRows(t)) != 1 || storedCooldown(t, fixture.Rule.Id, key) != nil {
		t.Fatal("a rule snoozed since it was loaded must not alert or start a cooldown")
	}
	if dedup.isDuplicate(key, 15*time.Minute) {
		t.Fatal("the alert held back by the snooze silences this instance after it")
	}
}

// Every error, trace name and conversation gets a row, so they must not pile up.
func testClaimDropsTheTokensThatAreOver(t *testing.T, fixture *dispatchFixture) {
	claim := func(token string, at time.Time) bool {
		t.Helper()
		return inTx(t, func(tx *sql.Tx) (bool, error) {
			return transactional.NotificationCooldownRepository.Claim(tx, fixture.Rule.Id, token, 15*time.Minute, at)
		})
	}
	now := time.Now().UTC()
	if !claim("over", now.Add(-20*time.Minute)) || !claim("running", now.Add(-10*time.Minute)) || !claim("new", now) {
		t.Fatal("three errors are three claims")
	}
	if claim("running", now) {
		t.Fatal("a running cooldown was claimed again")
	}
	if storedCooldown(t, fixture.Rule.Id, "over") != nil || storedCooldown(t, fixture.Rule.Id, "running") == nil || storedCooldown(t, fixture.Rule.Id, "new") == nil {
		t.Fatal("a claim keeps the cooldowns that are running and drops the others")
	}
}
