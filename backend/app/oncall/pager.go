package oncall

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/hooks"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/notifications"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
)

// EscalationChannelPolicyId extracts the policyId from an escalation
// channel's config; 0 means the config is missing or malformed.
func EscalationChannelPolicyId(configJSON json.RawMessage) int {
	var cfg struct {
		PolicyId int `json:"policyId"`
	}
	if err := json.Unmarshal(configJSON, &cfg); err != nil {
		return 0
	}
	return cfg.PolicyId
}

// OpenPageFromDispatch is registered as the notifications package's page
// opener (see notifications.RegisterPageOpener). It runs inside dispatch for
// rules targeting an escalation channel: instead of sending anything, it opens
// (or dedups into) a page; the escalator worker does all notifying.
func OpenPageFromDispatch(ctx context.Context, configJSON json.RawMessage, rule *models.NotificationRuleWithChannel, msg notifications.Message) (bool, error) {
	params, err := dispatchPageParams(configJSON, rule, msg)
	if err != nil {
		return false, err
	}
	opened, err := openPage(ctx, params)
	if err != nil {
		return false, err
	}
	if opened {
		Wake()
	}
	return opened, nil
}

// ApplyRulePage is the notifications.RulePager: it opens a rule's page, or
// resolves it for a recovery message, in the caller's transaction.
func ApplyRulePage(tx *sql.Tx, configJSON json.RawMessage, rule *models.NotificationRuleWithChannel, msg notifications.Message) (bool, error) {
	if msg.Recovered {
		return AutoResolveByDedupKeyTx(tx, rule.Id, msg.DedupToken, time.Now().UTC())
	}
	params, err := dispatchPageParams(configJSON, rule, msg)
	if err != nil {
		return false, err
	}
	return openPageInTx(tx, params)
}

func dispatchPageParams(configJSON json.RawMessage, rule *models.NotificationRuleWithChannel, msg notifications.Message) (openPageParams, error) {
	policyId := EscalationChannelPolicyId(configJSON)
	if policyId == 0 {
		return openPageParams{}, errors.New("escalation channel config has no policyId")
	}

	ruleId := rule.Id
	hash := ""
	if msg.Email != nil && msg.Email.Exception != nil {
		hash = msg.Email.Exception.Hash
	}
	return openPageParams{
		IssueHash: hash,
		PolicyId:  policyId,
		ProjectId: rule.ProjectId,
		RuleId:    &ruleId,
		RuleName:  rule.Name,
		RuleType:  rule.RuleType,
		Subject:   msg.Subject,
		Body:      msg.Body,
		URL:       msg.URL,
		Severity:  string(msg.Severity),
		DedupKey:  models.RulePageDedupKey(rule.Id, msg.DedupToken),
	}, nil
}

// OpenTestPage opens a real page for the channel test endpoint, exercising the
// full escalation loop. Reports false when the fire deduped into a previous
// test page that is still unresolved.
func OpenTestPage(ctx context.Context, policyId int, projectId uuid.UUID, channelId int, channelName string) (bool, error) {
	opened, err := openPage(ctx, openPageParams{
		PolicyId:  policyId,
		ProjectId: projectId,
		RuleName:  "Channel test",
		RuleType:  "test",
		Subject:   fmt.Sprintf("Test page from channel %q", channelName),
		Body:      "This is a test page sent from the escalation channel test button. Acknowledge or resolve it from the On-Call page.",
		Severity:  string(notifications.SeverityInfo),
		DedupKey:  fmt.Sprintf("test|channel:%d", channelId),
	})
	if err != nil {
		return false, err
	}
	if opened {
		Wake()
	}
	return opened, nil
}

type openPageParams struct {
	IssueHash string
	PolicyId  int
	ProjectId uuid.UUID
	RuleId    *int
	RuleName  string
	RuleType  string
	Subject   string
	Body      string
	URL       string
	Severity  string
	DedupKey  string
}

// openPage creates a page or bumps the unresolved page holding the dedup key.
// Returns true when a new page was created.
func openPage(ctx context.Context, params openPageParams) (bool, error) {
	opened, err := db.ExecuteTransactionContext(ctx, func(tx *sql.Tx) (bool, error) {
		return openPageInTx(tx, params)
	})
	if err != nil && db.IsUniqueViolation(err) {
		// Lost a race with a concurrent fire holding the same dedup key: the
		// other side created the page, so this fire is just an extra event.
		_, bumpErr := db.ExecuteTransactionContext(ctx, func(tx *sql.Tx) (bool, error) {
			return openPageInTx(tx, params)
		})
		return false, bumpErr
	}
	return opened, err
}

func openPageInTx(tx *sql.Tx, params openPageParams) (bool, error) {
	now := time.Now().UTC()

	existing, err := transactional.PageRepository.FindUnresolvedByDedupKey(tx, params.DedupKey)
	if err != nil {
		return false, err
	}
	if existing != nil {
		// Never resets the escalation clock and never re-notifies.
		return false, transactional.PageRepository.BumpEvent(tx, existing.Id, now)
	}

	policy, err := transactional.EscalationPolicyRepository.FindById(tx, params.PolicyId)
	if err != nil {
		return false, err
	}
	if policy == nil {
		return false, fmt.Errorf("escalation policy %d not found", params.PolicyId)
	}
	project, err := transactional.ProjectRepository.FindById(tx, params.ProjectId)
	if err != nil {
		return false, err
	}
	if project == nil || project.OrganizationId == nil || *project.OrganizationId != policy.OrganizationId {
		return false, fmt.Errorf("escalation policy %d does not belong to the project's organization", params.PolicyId)
	}

	// Urgency is resolved once at page open and remembered: a low-severity
	// duplicate bump must never flip an in-flight high-urgency page.
	policyUrgency := ""
	if parsedDefinition, defErr := ParsePolicyDefinition(policy.Definition); defErr == nil {
		policyUrgency = parsedDefinition.Urgency
	}

	policyId := policy.Id
	nextEscalationAt := now
	page := &models.Page{
		OrganizationId:   policy.OrganizationId,
		ProjectId:        params.ProjectId,
		PolicyId:         &policyId,
		PolicySnapshot:   policy.Definition,
		Urgency:          ResolveUrgency(policyUrgency, params.Severity),
		RuleId:           params.RuleId,
		RuleName:         params.RuleName,
		RuleType:         params.RuleType,
		Subject:          params.Subject,
		Body:             params.Body,
		URL:              params.URL,
		Severity:         params.Severity,
		Status:           models.PageStatusOpen,
		DedupKey:         params.DedupKey,
		EventCount:       1,
		LastEventAt:      now,
		EscalationLevel:  -1,
		RepeatIteration:  0,
		NextEscalationAt: &nextEscalationAt,
		CreatedAt:        now,
		UpdatedAt:        now,
	}
	id, err := transactional.PageRepository.Create(tx, page)
	if err != nil {
		return false, err
	}
	if params.RuleId != nil {
		if err := hooks.AlertFired(tx, hooks.Alert{ProjectID: params.ProjectId, RuleID: *params.RuleId, DeliveryID: fmt.Sprintf("page-%d", id), RuleType: params.RuleType, IssueHash: params.IssueHash, Subject: params.Subject, Body: params.Body}); err != nil {
			return false, err
		}
	}
	return true, nil
}
