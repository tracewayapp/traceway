package notifications

import (
	"context"
	"database/sql"
	"encoding/json"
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

type polledOutcome int

const (
	alertSent polledOutcome = iota
	// Another instance sent it within the cooldown.
	alertSentElsewhere
	// The rule's condition was edited since the evaluation. The edit reset the
	// rule's stored state, so the caller must not touch it.
	alertOutdated
	// Nobody was told: the rule was snoozed or switched off, or the send failed.
	alertUnsent
)

// dispatchPolled commits a polled rule's notification like dispatch, but only
// if no instance has sent it within the rule's cooldown: every instance
// evaluates every polled rule, and the in-memory cooldown is per instance.
// token is empty for a rule that sends one notification per evaluation, since
// two instances can name different subjects for the same alert.
func dispatchPolled(ctx context.Context, rule *models.NotificationRuleWithChannel, msg Message, token string) polledOutcome {
	var delivery transactionalRuleDelivery
	var sentElsewhere *models.NotificationCooldown

	outcome, err := db.ExecuteTransactionContext(ctx, func(tx *sql.Tx) (polledOutcome, error) {
		evaluated, err := lockEvaluatedRule(tx, rule.Id, rule.RuleType, rule.ChannelId, rule.Config)
		if err != nil {
			return alertUnsent, err
		}
		if evaluated.outdated {
			return alertOutdated, nil
		}
		if evaluated.held {
			return alertUnsent, nil
		}
		current, channel := evaluated.rule, evaluated.channel
		// Postgres refuses a NUL or invalid UTF-8, which an endpoint can carry.
		claimed, err := transactional.NotificationCooldownRepository.Claim(tx, rule.Id, sanitizeForDB(token), current.Cooldown(), time.Now().UTC())
		if err != nil {
			return alertUnsent, err
		}
		if !claimed {
			sentElsewhere, err = transactional.NotificationCooldownRepository.FindLatest(tx, rule.Id)
			return alertSentElsewhere, err
		}
		// The rule's name and severity and the channel may have been edited
		// since the rules were read.
		latest := *rule
		latest.Name, latest.Severity = current.Name, current.Severity
		latest.ChannelName, latest.ChannelType = channel.Name, channel.ChannelType
		delivery.rule = &latest
		return alertSent, delivery.persist(tx, channel, prepareRuleMessage(&latest, msg))
	})
	if err != nil {
		recordFiredNotification(rule, prepareRuleMessage(rule, msg), "failed", err.Error())
		traceway.CaptureException(fmt.Errorf("failed to schedule notification (rule=%d, channel=%s): %w", rule.Id, rule.ChannelName, err))
		return alertUnsent
	}
	if sentElsewhere != nil {
		cooldowns.seed(map[int]time.Time{rule.Id: sentElsewhere.LastFiredAt})
	}
	if outcome == alertSent {
		cooldowns.recordFire(rule.Id)
		delivery.afterCommit()
	}
	return outcome
}

type evaluatedRule struct {
	rule     *models.NotificationRule
	channel  *models.NotificationChannel
	outdated bool
	held     bool
}

// lockEvaluatedRule locks a rule and compares it with what an evaluation read:
// outdated when its condition was edited or it is gone, held when it may not
// notify right now. An evaluation of an outdated rule must not store state,
// because the edit reset it for the new condition, and one of a held rule must
// not record an alert as reported, or the alert is never sent.
func lockEvaluatedRule(tx *sql.Tx, ruleId int, ruleType string, channelId int, config json.RawMessage) (evaluatedRule, error) {
	current, err := transactional.NotificationRuleRepository.FindByIdForUpdate(tx, ruleId)
	if err != nil {
		return evaluatedRule{}, err
	}
	if current == nil || conditionEdited(ruleType, channelId, config, current) {
		return evaluatedRule{outdated: true}, nil
	}
	channel, err := transactional.NotificationChannelRepository.FindById(tx, channelId)
	if err != nil {
		return evaluatedRule{}, err
	}
	if channel == nil {
		return evaluatedRule{}, fmt.Errorf("channel %d not found", channelId)
	}
	snoozed := current.SnoozedUntil != nil && current.SnoozedUntil.After(time.Now())
	return evaluatedRule{rule: current, channel: channel, held: !current.Enabled || snoozed || !channel.Enabled}, nil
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
