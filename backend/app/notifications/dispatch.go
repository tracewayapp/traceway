package notifications

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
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

// dispatchGuard decides, inside the transaction that commits a notification,
// whether this instance may send it. What it writes commits with the
// notification or not at all.
type dispatchGuard func(tx *sql.Tx) (bool, error)

var (
	errHeldBack           = errors.New("notification held back")
	errChannelUnavailable = errors.New("failed to load channel")
)

// claimCooldown lets one of the instances evaluating a rule send its alert, and
// none again until the cooldown is over. dedupKey names what the alert is about
// when the rule cools down per error, trace name or conversation; it is empty
// when the whole rule does.
func claimCooldown(rule *models.NotificationRuleWithChannel, dedupKey string) dispatchGuard {
	cooldown := models.CooldownDuration(rule.CooldownMinutes)
	return func(tx *sql.Tx) (bool, error) {
		running, err := transactional.NotificationRuleCooldownRepository.Claim(tx, rule.Id, dedupKey, cooldown, time.Now().UTC())
		if running != nil && dedupKey != "" {
			// Counting from now would keep this instance quiet past the cooldown.
			dedup.recordAt(dedupKey, running.LastFiredAt)
		}
		return running == nil, err
	}
}

// unchangedRule holds back what an evaluation found when its rule was edited,
// snoozed or toggled since it was loaded, and keeps the rule from changing until
// the transaction ends. Stored or sent anyway, it would be about a condition the
// rule no longer has and undo the reset the edit just made. Only for polled rules:
// the next poll evaluates them again, while an upload is evaluated once.
func unchangedRule(ruleId int, updatedAt time.Time) dispatchGuard {
	return func(tx *sql.Tx) (bool, error) {
		current, err := transactional.NotificationRuleRepository.FindByIdForUpdate(tx, ruleId)
		return current != nil && current.UpdatedAt.Equal(updatedAt), err
	}
}

// dispatch durably commits the messages of one alert, all or none: escalation
// rules open a page, everything else lands in the outbox for the drain worker
// to deliver with retries. It performs no network I/O. Returns true only when
// the messages are persisted; false also when a guard held them back, which is
// not a failure and leaves no trace.
//
// The rule's row is locked before anything else. That serializes the instances
// alerting on one rule, and keeps an edit from landing between a guard's answer
// and the commit. Whoever locks a rule's page as well must take the rule first.
func dispatch(ctx context.Context, rule *models.NotificationRuleWithChannel, messages []Message, guards ...dispatchGuard) bool {
	prepared := make([]Message, len(messages))
	for i, msg := range messages {
		prepared[i] = prepareRuleMessage(rule, msg)
	}

	target := *rule
	delivery := transactionalRuleDelivery{rule: &target}
	_, err := db.ExecuteTransactionContext(ctx, func(tx *sql.Tx) (struct{}, error) {
		current, err := transactional.NotificationRuleRepository.FindByIdForUpdate(tx, rule.Id)
		if err != nil {
			return struct{}{}, err
		}
		if current == nil || !current.Enabled {
			return struct{}{}, errHeldBack
		}
		channel, err := transactional.NotificationChannelRepository.FindById(tx, rule.ChannelId)
		if err != nil || channel == nil {
			return struct{}{}, errChannelUnavailable
		}
		target.ChannelName, target.ChannelType = channel.Name, channel.ChannelType
		for _, allowed := range guards {
			ok, err := allowed(tx)
			if err != nil {
				return struct{}{}, err
			}
			if !ok {
				return struct{}{}, errHeldBack
			}
		}
		for _, msg := range prepared {
			if err := delivery.persist(tx, channel, msg); err != nil {
				return struct{}{}, err
			}
		}
		return struct{}{}, nil
	})
	if errors.Is(err, errHeldBack) {
		return false
	}
	if err != nil {
		if !errors.Is(err, errChannelUnavailable) {
			traceway.CaptureException(fmt.Errorf("failed to schedule notification (rule=%d, channel=%s): %w", rule.Id, target.ChannelName, err))
		}
		// Nothing was committed, so the terminal hook can never record this
		// delivery; the audit row must be written here or the notification
		// vanishes from the history entirely.
		for _, msg := range prepared {
			recordFiredNotification(&target, msg, "failed", err.Error())
		}
		return false
	}
	delivery.afterCommit()
	return true
}

// dispatchEvent sends the alert of an on-ingest rule about one error, trace
// name or conversation, at most once per cooldown over all instances.
func dispatchEvent(ctx context.Context, rule *models.NotificationRuleWithChannel, dedupKey string, msg Message) {
	// Record before dispatch: a persistently failing dispatch retries once
	// per cooldown window, never on every ingest event.
	dedup.record(dedupKey)
	dispatch(ctx, rule, []Message{msg}, claimCooldown(rule, dedupKey))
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
