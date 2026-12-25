package notifications

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"reflect"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/hooks"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/outbox"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
	"github.com/tracewayapp/traceway/backend/v2/app/traceway"
)

func sanitizeForDB(s string) string {
	s = strings.ReplaceAll(s, "\x00", "")
	if !utf8.ValidString(s) {
		s = strings.ToValidUTF8(s, "\uFFFD")
	}
	return s
}

// dispatchGuard decides, inside the transaction that commits an alert, whether
// it may be sent. What it writes commits with the alert or not at all.
type dispatchGuard func(tx *sql.Tx, current evaluatedRule) (bool, error)

var errHeldBack = errors.New("notification held back")

// conditionUnchanged holds back what an evaluation found when the rule's
// condition was edited since. Only for polled rules: the next poll evaluates
// the new condition, while an upload is evaluated once.
func conditionUnchanged(_ *sql.Tx, current evaluatedRule) (bool, error) {
	return !current.outdated, nil
}

// claimCooldown lets one of the instances evaluating a rule send its alert, and
// none again until the cooldown is over. token names what the alert is about
// when the rule cools down per error, trace name or conversation, and is empty
// when the whole rule does. An instance that loses the claim gets the time the
// alert was sent, so it cools down with the others and not from now on.
func claimCooldown(token string, lost func(sentAt time.Time)) dispatchGuard {
	return func(tx *sql.Tx, current evaluatedRule) (bool, error) {
		claimed, err := transactional.NotificationCooldownRepository.Claim(tx, current.rule.Id, token, current.rule.Cooldown(), time.Now().UTC())
		if err != nil || claimed {
			return claimed, err
		}
		running, err := transactional.NotificationCooldownRepository.Find(tx, current.rule.Id, token)
		if running != nil {
			lost(running.LastFiredAt)
		}
		return false, err
	}
}

// dispatch durably commits the messages of one alert, all or none: escalation
// rules open a page, everything else lands in the outbox for the drain worker
// to deliver with retries. It performs no network I/O. It returns true only
// when the messages are persisted; false also when the rule may not notify
// right now or a guard said no, which is not a failure and leaves no trace.
//
// The rule's row is locked first. That serializes the instances alerting on one
// rule and keeps an edit from landing between a guard's answer and the commit.
// Whoever locks a rule's page as well must take the rule first.
func dispatch(ctx context.Context, rule *models.NotificationRuleWithChannel, messages []Message, guards ...dispatchGuard) bool {
	latest := *rule
	delivery := transactionalRuleDelivery{rule: &latest}
	_, err := db.ExecuteTransactionContext(ctx, func(tx *sql.Tx) (struct{}, error) {
		current, err := lockEvaluatedRule(tx, rule.Id, rule.RuleType, rule.ChannelId, rule.Config)
		if err != nil {
			return struct{}{}, err
		}
		if current.held {
			return struct{}{}, errHeldBack
		}
		// The rule and its channel may have been edited since the rules were read.
		latest.Name, latest.Severity = current.rule.Name, current.rule.Severity
		latest.ChannelId, latest.ChannelName, latest.ChannelType = current.channel.Id, current.channel.Name, current.channel.ChannelType
		for _, allowed := range guards {
			if ok, err := allowed(tx, current); err != nil {
				return struct{}{}, err
			} else if !ok {
				return struct{}{}, errHeldBack
			}
		}
		for _, msg := range messages {
			if err := delivery.persist(tx, current.channel, prepareRuleMessage(&latest, msg)); err != nil {
				return struct{}{}, err
			}
		}
		return struct{}{}, nil
	})
	if errors.Is(err, errHeldBack) {
		return false
	}
	if err != nil {
		traceway.CaptureException(fmt.Errorf("failed to schedule notification (rule=%d, channel=%s): %w", rule.Id, latest.ChannelName, err))
		// Nothing was committed, so the terminal hook can never record this
		// delivery; the audit row must be written here or the notification
		// vanishes from the history entirely.
		for _, msg := range messages {
			recordFiredNotification(&latest, prepareRuleMessage(&latest, msg), "failed", err.Error())
		}
		return false
	}
	delivery.afterCommit()
	return true
}

// dispatchPolled sends what an evaluation of a polled rule found. Every instance
// evaluates every polled rule, so one of them has to claim the rule's cooldown.
// A rule that alerts per series keeps that itself, and a recovery neither waits
// for the cooldown nor starts it.
func dispatchPolled(ctx context.Context, rule *models.NotificationRuleWithChannel, result *EvalResult) bool {
	messages := result.Messages
	if len(messages) == 0 {
		messages = []Message{result.Message}
	}
	guards := []dispatchGuard{conditionUnchanged}
	claims := result.Fired && !isPerSeriesRule(rule.RuleType, rule.Config)
	if claims {
		guards = append(guards, claimCooldown("", func(sentAt time.Time) {
			cooldowns.seed(map[int]time.Time{rule.Id: sentAt})
		}))
	}
	if result.guard != nil {
		guards = append(guards, result.guard)
	}
	sent := dispatch(ctx, rule, messages, guards...)
	if sent && claims {
		cooldowns.recordFire(rule.Id)
	}
	return sent
}

// dispatchEvent sends the alert of an on-ingest rule about one error, trace name
// or conversation, at most once per cooldown over all instances.
func dispatchEvent(ctx context.Context, rule *models.NotificationRuleWithChannel, dedupKey string, msg Message) {
	// Recorded before the send, so one that keeps failing is retried once per
	// cooldown and not on every upload, but only once the rule may notify: an
	// alert a snooze held back must not silence the ones after the snooze.
	record := func(*sql.Tx, evaluatedRule) (bool, error) {
		dedup.record(dedupKey)
		return true, nil
	}
	dispatch(ctx, rule, []Message{msg}, record, claimCooldown(dedupKey, func(sentAt time.Time) {
		dedup.recordAt(dedupKey, sentAt)
	}))
}

// evaluatedRule is a rule as it is stored by the time its evaluation is done.
type evaluatedRule struct {
	rule    *models.NotificationRule
	channel *models.NotificationChannel
	// The condition was edited, which reset the rule's stored state. An
	// evaluation of the old condition must not store any.
	outdated bool
	// The rule may not notify right now: it is gone, switched off or snoozed.
	held bool
}

// lockEvaluatedRule locks a rule and compares it with what an evaluation read.
func lockEvaluatedRule(tx *sql.Tx, ruleId int, ruleType string, channelId int, config json.RawMessage) (evaluatedRule, error) {
	current, err := transactional.NotificationRuleRepository.FindByIdForUpdate(tx, ruleId)
	if err != nil {
		return evaluatedRule{}, err
	}
	if current == nil {
		return evaluatedRule{outdated: true, held: true}, nil
	}
	channel, err := transactional.NotificationChannelRepository.FindById(tx, current.ChannelId)
	if err != nil {
		return evaluatedRule{}, err
	}
	if channel == nil {
		return evaluatedRule{}, fmt.Errorf("channel %d not found", current.ChannelId)
	}
	snoozed := current.SnoozedUntil != nil && current.SnoozedUntil.After(time.Now())
	return evaluatedRule{
		rule:     current,
		channel:  channel,
		outdated: conditionEdited(ruleType, channelId, config, current),
		held:     !current.Enabled || snoozed || !channel.Enabled,
	}, nil
}

// conditionEdited compares the parts of a rule whose edit resets its state and
// cooldown. A new name or severity does not make an evaluation wrong.
func conditionEdited(ruleType string, channelId int, config json.RawMessage, current *models.NotificationRule) bool {
	return current.RuleType != ruleType || current.ChannelId != channelId || !SameRuleConfig(current.Config, config)
}

// SameRuleConfig ignores the order of the keys and the spacing.
func SameRuleConfig(a, b json.RawMessage) bool {
	var left, right any
	if json.Unmarshal(a, &left) != nil || json.Unmarshal(b, &right) != nil {
		return false
	}
	return reflect.DeepEqual(left, right)
}

func prepareRuleMessage(rule *models.NotificationRuleWithChannel, msg Message) Message {
	// Endpoints and trace names come from clients. PostgreSQL refuses a NUL or
	// invalid UTF-8, and that would fail the other messages of the alert too.
	msg.Subject = sanitizeForDB(msg.Subject)
	msg.Body = sanitizeForDB(msg.Body)
	msg.URL = sanitizeForDB(msg.URL)
	msg.RuleType = rule.RuleType
	msg.RuleName = rule.Name
	// The rule's severity grades the alert, not the notice that closes it.
	if rule.Severity != "" && !msg.Recovered {
		msg.Severity = Severity(rule.Severity)
	}
	link := dashboardURL(msg.URL)
	pinned := dashboardURL(withProjectId(msg.URL, rule.ProjectId))
	// Slack and GitHub show only the body's link, so it is pinned too.
	if pinned != link {
		msg.Body = strings.ReplaceAll(msg.Body, "View details: "+link, "View details: "+pinned)
	}
	msg.URL = pinned
	return msg
}

// withProjectId pins a dashboard path to the rule's project. Without it the
// link opens whichever project the reader had selected last, which in an
// organization with several projects is usually another one.
func withProjectId(path string, projectId uuid.UUID) string {
	if !strings.HasPrefix(path, "/") || projectId == uuid.Nil || strings.Contains(path, "projectId=") {
		return path
	}
	separator := "?"
	if strings.Contains(path, "?") {
		separator = "&"
	}
	return path + separator + "projectId=" + projectId.String()
}

func enqueueRuleMessage(tx *sql.Tx, rule *models.NotificationRuleWithChannel, channel *models.NotificationChannel, msg Message) (int, error) {
	id, err := outbox.Enqueue(tx, outbox.Delivery{
		Kind:        models.OutboxKindRule,
		AdapterType: channel.ChannelType,
		// Snapshot: later channel edits do not affect queued sends.
		AdapterConfig: json.RawMessage(channel.Config),
		Message:       msg,
		RuleId:        &rule.Id,
		ProjectId:     &rule.ProjectId,
		ChannelName:   channel.Name,
	})
	if err == nil && !msg.Recovered {
		hash := ""
		if msg.Email != nil && msg.Email.Exception != nil {
			hash = msg.Email.Exception.Hash
		}
		err = hooks.AlertFired(tx, hooks.Alert{ProjectID: rule.ProjectId, RuleID: rule.Id, DeliveryID: fmt.Sprintf("delivery-%d", id), RuleType: rule.RuleType, IssueHash: hash, Subject: msg.Subject, Body: msg.Body})
	}
	return id, err
}

func recordFiredNotification(rule *models.NotificationRuleWithChannel, msg Message, status string, errorMsg string) {
	go writeFiredNotification(rule, msg, status, errorMsg)
}

func writeFiredNotification(rule *models.NotificationRuleWithChannel, msg Message, status, errorMsg string) {
	defer traceway.Recover()
	err := telemetry.FiredNotificationRepository.Insert(context.Background(), telemetry.FiredNotification{
		ProjectId:   rule.ProjectId,
		RuleId:      rule.Id,
		RuleType:    rule.RuleType,
		RuleName:    rule.Name,
		ChannelType: rule.ChannelType,
		ChannelName: rule.ChannelName,
		Severity:    string(msg.Severity),
		Subject:     sanitizeForDB(msg.Subject),
		Body:        sanitizeForDB(msg.Body),
		Status:      status,
		ErrorMsg:    sanitizeForDB(errorMsg),
		Endpoint:    msg.Endpoint,
		URL:         msg.URL,
		FiredAt:     time.Now().UTC(),
	})
	if err != nil {
		traceway.CaptureException(fmt.Errorf("failed to record fired notification to ClickHouse: %w", err))
	}
}
