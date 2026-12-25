package models

import (
	"encoding/json"
	"math"
	"time"

	"github.com/google/uuid"
)

type NotificationChannel struct {
	Id          int             `json:"id" lit:"id"`
	ProjectId   uuid.UUID       `json:"projectId" lit:"project_id"`
	Name        string          `json:"name" lit:"name"`
	ChannelType string          `json:"channelType" lit:"channel_type"`
	Config      json.RawMessage `json:"config" lit:"config"`
	Enabled     bool            `json:"enabled" lit:"enabled"`
	CreatedBy   *int            `json:"createdBy" lit:"created_by"`
	CreatedAt   time.Time       `json:"createdAt" lit:"created_at"`
	UpdatedAt   time.Time       `json:"updatedAt" lit:"updated_at"`
}

type NotificationRule struct {
	Id              int             `json:"id" lit:"id"`
	ProjectId       uuid.UUID       `json:"projectId" lit:"project_id"`
	ChannelId       int             `json:"channelId" lit:"channel_id"`
	Name            string          `json:"name" lit:"name"`
	RuleType        string          `json:"ruleType" lit:"rule_type"`
	Config          json.RawMessage `json:"config" lit:"config"`
	Enabled         bool            `json:"enabled" lit:"enabled"`
	CooldownMinutes int             `json:"cooldownMinutes" lit:"cooldown_minutes"`
	Severity        string          `json:"severity" lit:"severity"`
	SnoozedUntil    *time.Time      `json:"snoozedUntil" lit:"snoozed_until"`
	CreatedBy       *int            `json:"createdBy" lit:"created_by"`
	CreatedAt       time.Time       `json:"createdAt" lit:"created_at"`
	UpdatedAt       time.Time       `json:"updatedAt" lit:"updated_at"`
}

type NotificationHistoryEntry struct {
	RuleId       int       `json:"ruleId"`
	RuleType     string    `json:"ruleType"`
	RuleName     string    `json:"ruleName"`
	ChannelType  string    `json:"channelType"`
	ChannelName  string    `json:"channelName"`
	Severity     string    `json:"severity"`
	Subject      string    `json:"subject"`
	Body         string    `json:"body"`
	Status       string    `json:"status"`
	ErrorMessage string    `json:"errorMessage"`
	URL          string    `json:"url"`
	CreatedAt    time.Time `json:"createdAt"`
}

type NotificationRuleWithChannel struct {
	Id              int             `json:"id" lit:"id"`
	ProjectId       uuid.UUID       `json:"projectId" lit:"project_id"`
	ChannelId       int             `json:"channelId" lit:"channel_id"`
	Name            string          `json:"name" lit:"name"`
	RuleType        string          `json:"ruleType" lit:"rule_type"`
	Config          json.RawMessage `json:"config" lit:"config"`
	Enabled         bool            `json:"enabled" lit:"enabled"`
	CooldownMinutes int             `json:"cooldownMinutes" lit:"cooldown_minutes"`
	Severity        string          `json:"severity" lit:"severity"`
	SnoozedUntil    *time.Time      `json:"snoozedUntil" lit:"snoozed_until"`
	CreatedBy       *int            `json:"createdBy" lit:"created_by"`
	CreatedAt       time.Time       `json:"createdAt" lit:"created_at"`
	UpdatedAt       time.Time       `json:"updatedAt" lit:"updated_at"`
	ChannelName     string          `json:"channelName" lit:"channel_name"`
	ChannelType     string          `json:"channelType" lit:"channel_type"`
	// LastFiredAt is the rule-wide cooldown. Only the polled evaluator's query reads it.
	LastFiredAt *time.Time `json:"-" lit:"last_fired_at"`
}

// NotificationRuleFiring is an alert a rule sent and has not yet closed, keyed
// by the alert's dedup token, which also names its escalation page.
// SilentSince is set while the alert's subject reports no data.
// LastNotifiedAt is when the alert was last sent; the rule's cooldown is
// measured from it, so a restart or another instance does not send it again.
type NotificationRuleFiring struct {
	Id             int        `json:"id" lit:"id"`
	RuleId         int        `json:"ruleId" lit:"rule_id"`
	Token          string     `json:"token" lit:"token"`
	Since          time.Time  `json:"since" lit:"since"`
	SilentSince    *time.Time `json:"silentSince" lit:"silent_since"`
	LastNotifiedAt *time.Time `json:"lastNotifiedAt" lit:"last_notified_at"`
}

// NotifiedAt falls back to when the alert opened for rows written before
// last_notified_at existed.
func (f *NotificationRuleFiring) NotifiedAt() time.Time {
	if f.LastNotifiedAt != nil {
		return *f.LastNotifiedAt
	}
	return f.Since
}

// NotificationRuleCooldown is when a rule last alerted, about one thing (an
// error, a trace name, a conversation) or, with an empty TokenKey, at all. All
// instances share it, so one of them alerting holds back the others.
type NotificationRuleCooldown struct {
	Id          int       `lit:"id"`
	RuleId      int       `lit:"rule_id"`
	TokenKey    string    `lit:"token_key"`
	LastFiredAt time.Time `lit:"last_fired_at"`
}

// CooldownDuration converts a rule's cooldown setting, which has no upper limit,
// without overflowing into a negative duration.
func CooldownDuration(minutes int) time.Duration {
	return time.Duration(min(int64(minutes), math.MaxInt64/int64(time.Minute))) * time.Minute
}

func CoolingDown(lastFiredAt *time.Time, cooldown time.Duration, now time.Time) bool {
	return lastFiredAt != nil && cooldown > 0 && now.Sub(*lastFiredAt) < cooldown
}
