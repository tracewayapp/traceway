package notifications

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/google/uuid"
	"github.com/tracewayapp/lit/v2"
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

// dispatch durably commits the notification: escalation rules open a page,
// everything else lands in the outbox for the drain worker to deliver with
// retries. It performs no network I/O. Returns true only when the commitment
// is persisted; callers use it to gate dedup recording, and the cooldown is
// recorded here at enqueue time (the durable promise) so a rule cannot
// re-fire while the outbox is still retrying.
func dispatch(ctx context.Context, rule *models.NotificationRuleWithChannel, msg Message) bool {
	msg = prepareRuleMessage(rule, msg)

	channel, dbErr := db.ExecuteTransactionContext(ctx, func(tx *sql.Tx) (*models.NotificationChannel, error) {
		return transactional.NotificationChannelRepository.FindById(tx, rule.ChannelId)
	})
	if dbErr != nil || channel == nil {
		recordFiredNotification(rule, msg, "failed", "failed to load channel")
		return false
	}

	// Escalation channels do not send anything themselves: they open (or
	// dedup into) an on-call page, and the escalator + outbox do all
	// notifying. The page open is itself the durable commitment.
	if channel.ChannelType == "escalation" {
		if pageOpener == nil {
			recordFiredNotification(rule, msg, "failed", "escalation pager not initialized")
			return false
		}
		opened, err := pageOpener(ctx, channel.Config, rule, msg)
		if err != nil {
			recordFiredNotification(rule, msg, "failed", err.Error())
			traceway.CaptureException(fmt.Errorf("failed to open page (rule=%d): %w", rule.Id, err))
			return false
		}
		cooldowns.recordFire(rule.Id)
		status := "sent"
		if !opened {
			status = "deduped"
		}
		recordFiredNotification(rule, msg, status, "")
		return true
	}

	_, err := db.ExecuteTransactionContext(ctx, func(tx *sql.Tx) (int, error) {
		if reported, err := reportedElsewhere(tx, rule, msg); reported || err != nil {
			return 0, err
		}
		return enqueueRuleMessage(tx, rule, channel, msg)
	})
	if err != nil {
		// No outbox row exists, so the terminal hook can never record this
		// delivery; the audit row must be written here or the notification
		// vanishes from the history entirely.
		recordFiredNotification(rule, msg, "failed", "failed to enqueue: "+err.Error())
		traceway.CaptureException(fmt.Errorf("failed to enqueue notification (rule=%d, channel=%s): %w", rule.Id, rule.ChannelName, err))
		return false
	}

	if !msg.Recovered {
		cooldowns.recordFire(rule.Id)
	}
	outbox.Wake()
	return true
}

// alertKey tells the alerts of a rule about one thing from those about others. The other instances look
// for it, Rust ones too (notifications/delivery.rs).
func alertKey(rule *models.NotificationRuleWithChannel, msg Message) string {
	if msg.Recovered {
		return ""
	}
	about := ""
	if eventRuleTypes[rule.RuleType] || isPerSeriesRule(rule.RuleType, rule.Config) {
		about = msg.DedupToken
	}
	sum := sha256.Sum256([]byte(about))
	return fmt.Sprintf("rule:%d:%s", rule.Id, hex.EncodeToString(sum[:8]))
}

var eventRuleTypes = map[string]bool{
	"new_error":            true,
	"error_regression":     true,
	"ai_trace_cost":        true,
	"ai_conversation_cost": true,
	"ai_flagged_content":   true,
	"check_down":           true,
}

// reportedElsewhere reports whether another instance queued this alert within the rule's cooldown. The
// instances evaluate the same data, and each knows only the cooldowns it started itself. The rule stays
// locked until the transaction ends, so of two that ask at once the second finds what the first queued.
func reportedElsewhere(tx *sql.Tx, rule *models.NotificationRuleWithChannel, msg Message) (bool, error) {
	if db.Driver != lit.PostgreSQL || msg.Recovered || statefulRuleTypes[rule.RuleType] || rule.RuleType == "check_down" {
		return false, nil
	}
	if _, err := transactional.NotificationRuleRepository.FindByIdForUpdate(tx, rule.Id); err != nil {
		return false, err
	}
	minutes := rule.CooldownMinutes
	if rule.RuleType == "new_error" {
		minutes = max(minutes, 1)
	}
	after := time.Now().UTC().Add(-time.Duration(minutes) * time.Minute)
	return transactional.OutboxRepository.QueuedSince(tx, alertKey(rule, msg), rule.Id, after)
}

func prepareRuleMessage(rule *models.NotificationRuleWithChannel, msg Message) Message {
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
		CancelKey:     alertKey(rule, msg),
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
