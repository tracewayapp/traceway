package notifications

import (
	"database/sql"
	"fmt"

	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
	"github.com/tracewayapp/traceway/backend/v2/app/synthetics"
	"github.com/tracewayapp/traceway/backend/v2/app/traceway"
)

// checkRuleAttempts bounds how often one rule's alert is tried before it is
// recorded as failed and skipped.
const checkRuleAttempts = 2

type failedRuleDelivery struct {
	rule *models.NotificationRuleWithChannel
	msg  Message
	err  error
}

// PersistCheckStateChange is the synthetics transition writer (registered in
// cmd/run.go). It runs inside the transaction that records the transition,
// once per transition, under the run claim, and schedules every check_down
// rule there: an escalation rule opens its page (or, on recovery, resolves
// it), any other rule queues an outbox delivery. Sending happens later, in the
// outbox drain, so an unreachable channel or a revoked token never reaches
// this transaction.
//
// Each rule is scheduled in its own savepoint and tried twice. A rule that
// still fails is rolled back, recorded as a failed notification after commit
// and skipped, so one broken rule neither holds back the monitor nor silences
// the other rules.
//
// There is no cooldown: transitions are already one per outage edge, and an
// in-memory cooldown would hold back a new outage whose recovery another
// replica handled. A snooze mutes notices, but never the resolve of a page an
// outage opened, which would otherwise stay open.
func PersistCheckStateChange(tx *sql.Tx, transition synthetics.StateTransition) (func(), error) {
	rules, err := transactional.NotificationRuleRepository.FindEnabledEventRules(tx, transition.Check.ProjectId)
	if err != nil {
		return nil, err
	}
	recovered := transition.To == models.CheckStatusUp
	var project *models.Project
	var deliveries []transactionalRuleDelivery
	var failures []failedRuleDelivery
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
				return nil, fmt.Errorf("monitor %d belongs to missing project %s", transition.Check.Id, transition.Check.ProjectId)
			}
		}
		var msg Message
		if recovered {
			msg = buildCheckRecoveredMessage(&transition.Check, project.Name)
		} else {
			msg = buildCheckDownMessage(&transition.Check, transition.ErrorMsg, project.Name)
		}
		msg = prepareRuleMessage(rule, msg)

		var d transactionalRuleDelivery
		failed, err := db.SavepointRetry(tx, "check_rule_alert", checkRuleAttempts, func() error {
			d = transactionalRuleDelivery{}
			channel, err := transactional.NotificationChannelRepository.FindById(tx, rule.ChannelId)
			if err != nil || channel == nil || !channel.Enabled {
				return err
			}
			d.rule = rule
			return d.persist(tx, channel, msg)
		})
		if err != nil {
			return nil, err
		}
		if failed != nil {
			failures = append(failures, failedRuleDelivery{rule: rule, msg: msg, err: failed})
			continue
		}
		if d.rule != nil {
			deliveries = append(deliveries, d)
		}
	}
	return func() {
		for _, d := range deliveries {
			d.afterCommit()
		}
		for _, f := range failures {
			writeFiredNotification(f.rule, f.msg, "failed", f.err.Error())
			traceway.CaptureException(fmt.Errorf("monitor %d alert for rule %d was not scheduled: %w", transition.Check.Id, f.rule.Id, f.err))
		}
	}, nil
}
