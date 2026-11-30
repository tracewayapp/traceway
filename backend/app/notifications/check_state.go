package notifications

import (
	"context"
	"database/sql"
	"fmt"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
	"github.com/tracewayapp/traceway/backend/v2/app/synthetics"
	"github.com/tracewayapp/traceway/backend/v2/app/traceway"
)

// PageResolver auto-resolves the unresolved page a check_down rule opened,
// identified by its rule-scoped dedup token. Implemented by the oncall
// package and registered from cmd/run.go (notifications cannot import oncall).
type PageResolver func(ctx context.Context, ruleId int, dedupToken string) error

var pageResolver PageResolver

func RegisterPageResolver(resolver PageResolver) {
	pageResolver = resolver
}

// OnCheckStateChange handles standalone transition notifications. The monitor
// executor uses PersistCheckStateChange while it still owns the state transaction.
func OnCheckStateChange(transition synthetics.StateTransition) {
	ctx := context.Background()
	defer traceway.Recover()

	rules, err := db.ExecuteTransactionContext(ctx, func(tx *sql.Tx) ([]*models.NotificationRuleWithChannel, error) {
		return transactional.NotificationRuleRepository.FindEnabledEventRules(tx, transition.Check.ProjectId)
	})
	if err != nil {
		traceway.CaptureException(fmt.Errorf("failed to load event notification rules for check transition: %w", err))
		return
	}

	wentDown := transition.To == models.CheckStatusDown
	recovered := transition.From == models.CheckStatusDown && transition.To == models.CheckStatusUp
	if !wentDown && !recovered {
		return
	}

	projectName := ""
	for _, rule := range rules {
		if rule.RuleType != "check_down" {
			continue
		}
		dedupKey := checkDownDedupKey(rule.Id, transition.Check.Id)

		// Ending an outage is not a notification, so a snooze does not hold it
		// back: the next outage must alert, and the page this one opened must
		// close. Escalation-channel rules never dispatch a recovery, which
		// would open a fresh "recovered" page that stays open forever.
		if recovered {
			dedup.forget(dedupKey)
			if rule.ChannelType == "escalation" {
				if pageResolver != nil {
					if err := pageResolver(ctx, rule.Id, checkPageDedupToken(transition.Check.Id)); err != nil {
						traceway.CaptureException(fmt.Errorf("failed to auto-resolve page for recovered check %d (rule=%d): %w", transition.Check.Id, rule.Id, err))
					}
				}
				continue
			}
		}

		if rule.SnoozedUntil != nil && rule.SnoozedUntil.After(time.Now()) {
			continue
		}
		if projectName == "" {
			projectName = getProjectName(ctx, transition.Check.ProjectId)
		}

		if wentDown {
			if dedup.isDuplicate(dedupKey, time.Duration(rule.CooldownMinutes)*time.Minute) {
				continue
			}
			msg := buildCheckDownMessage(&transition.Check, transition.ErrorMsg, projectName)
			// Record before dispatch so a failed dispatch still respects cooldown.
			dedup.record(dedupKey)
			dispatch(ctx, rule, msg)
			continue
		}

		dispatch(ctx, rule, buildCheckRecoveredMessage(&transition.Check, projectName))
	}
}

// checkPageDedupToken must match the DedupToken set on check_down messages,
// so recovery can find the page the down transition opened.
func checkPageDedupToken(checkId int) string {
	return fmt.Sprintf("check:%d", checkId)
}

// PersistCheckStateChange is called once per actual transition, under the run
// claim. A process-local cooldown here would suppress a new outage if another
// replica handled the intervening recovery.
func PersistCheckStateChange(tx *sql.Tx, transition synthetics.StateTransition) (func(), error) {
	rules, err := transactional.NotificationRuleRepository.FindEnabledEventRules(tx, transition.Check.ProjectId)
	if err != nil {
		return nil, err
	}
	var project *models.Project
	var deliveries []transactionalRuleDelivery
	recovered := transition.To == models.CheckStatusUp
	for _, rule := range rules {
		if rule.RuleType != "check_down" {
			continue
		}
		if rule.SnoozedUntil != nil && rule.SnoozedUntil.After(transition.At) && !(recovered && rule.ChannelType == "escalation") {
			continue
		}
		if project == nil {
			project, err = transactional.ProjectRepository.FindById(tx, transition.Check.ProjectId)
			if err != nil {
				return nil, err
			}
			if project == nil {
				return nil, fmt.Errorf("missing monitor project %s", transition.Check.ProjectId)
			}
		}
		channel, err := transactional.NotificationChannelRepository.FindById(tx, rule.ChannelId)
		if err != nil {
			return nil, err
		}
		if channel == nil || !channel.Enabled {
			continue
		}
		var msg Message
		if recovered {
			msg = buildCheckRecoveredMessage(&transition.Check, project.Name)
		} else {
			msg = buildCheckDownMessage(&transition.Check, transition.ErrorMsg, project.Name)
		}
		d := transactionalRuleDelivery{rule: rule}
		if err := d.persist(tx, channel, prepareRuleMessage(rule, msg)); err != nil {
			return nil, fmt.Errorf("persist check notification for rule %d: %w", rule.Id, err)
		}
		deliveries = append(deliveries, d)
	}
	return func() {
		for _, d := range deliveries {
			if !recovered {
				cooldowns.recordFire(d.rule.Id)
			}
			d.afterCommit()
		}
	}, nil
}
