package models

import (
	"encoding/json"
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

func (r *NotificationRule) Cooldown() time.Duration {
	minutes := r.CooldownMinutes
	if r.RuleType == "new_error" {
		// Uploads that arrive together all find an error new.
		minutes = max(minutes, 1)
	}
	return time.Duration(minutes) * time.Minute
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

// NotificationCooldown is when a rule last alerted: a polled rule at all, an
// on-ingest rule about one error, trace name or conversation, which DedupKey
// tells apart. It is kept in the main DB because every instance evaluates rules.
type NotificationCooldown struct {
	Id          int       `json:"id" lit:"id"`
	RuleId      int       `json:"ruleId" lit:"rule_id"`
	DedupKey    string    `json:"dedupKey" lit:"dedup_key"`
	LastFiredAt time.Time `json:"lastFiredAt" lit:"last_fired_at"`
}
