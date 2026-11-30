package notifications

import (
	"database/sql"
	"fmt"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
	"github.com/tracewayapp/traceway/backend/v2/app/synthetics"
	"github.com/tracewayapp/traceway/backend/v2/app/traceway"
)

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
// A rule that cannot be scheduled is skipped and recorded as a failed
// notification after commit, so one broken rule neither holds back the
// monitor nor silences the other rules. That needs no savepoint: a rule fails
// on its own (no policy, a policy of another organization) before it writes
// anything, and a Go error leaves the transaction usable. A failed statement
// means the main DB is failing; on PostgreSQL it aborts the transaction, the
// commit fails and the whole run is retried. Resolving a page can only fail
// that way, so a recovery whose page cannot be resolved fails the run too,
// on SQLite as well.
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
	now := time.Now()
	var project *models.Project
	var deliveries []transactionalRuleDelivery
	var failures []failedRuleDelivery
	for _, rule := range rules {
		if rule.RuleType != "check_down" {
			continue
		}
		resolvesPage := recovered && rule.ChannelType == "escalation"
		if rule.SnoozedUntil != nil && rule.SnoozedUntil.After(now) && !resolvesPage {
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

		channel, err := transactional.NotificationChannelRepository.FindById(tx, rule.ChannelId)
		if err != nil {
			return nil, err
		}
		// A channel disabled since the rules were read stops new notices, but
		// the page an outage opened must still close.
		if channel == nil || (!channel.Enabled && !resolvesPage) {
			continue
		}
		d := transactionalRuleDelivery{rule: rule}
		if err := d.persist(tx, channel, msg); err != nil {
			// Committing Up while the outage's page stays open would keep
			// paging on-call for a monitor that recovered.
			if resolvesPage {
				return nil, fmt.Errorf("resolve the page of rule %d: %w", rule.Id, err)
			}
			failures = append(failures, failedRuleDelivery{rule: rule, msg: msg, err: err})
			continue
		}
		deliveries = append(deliveries, d)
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
