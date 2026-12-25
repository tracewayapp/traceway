package notifications

import (
	"context"
	"database/sql"
	"fmt"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/config"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
	"github.com/tracewayapp/traceway/backend/v2/app/traceway"
)

type EvalResult struct {
	Fired      bool
	Recovered  bool
	Message    Message
	Messages   []Message
	Recoveries []Message
	// Grouped metric deliveries commit with their firing state.
	seriesCommitted bool
	// guard commits what the evaluation found together with its messages.
	guard dispatchGuard
}

func StartEvaluator(ctx context.Context) {
	config.Logln("Starting notification evaluator")
	startDedupPurger(ctx)
	registerReportHook()
	go startPolledLoop(ctx)
}

func pollInterval() time.Duration {
	return config.PollSeconds(config.Config.NotificationPollSeconds, 60)
}

func startPolledLoop(ctx context.Context) {
	defer traceway.Recover()

	ticker := time.NewTicker(pollInterval())
	defer ticker.Stop()

	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			traceway.RunTask(ctx, "notifications.evaluate", evaluatePolledRules)
		}
	}
}

func evaluatePolledRules(ctx context.Context) {
	rules, err := db.ExecuteTransactionContext(ctx, func(tx *sql.Tx) ([]*models.NotificationRuleWithChannel, error) {
		return transactional.NotificationRuleRepository.FindEnabledPolledRules(tx)
	})
	if err != nil {
		traceway.CaptureExceptionContext(ctx, fmt.Errorf("failed to load polled notification rules: %w", err))
		return
	}
	if len(rules) == 0 {
		traceway.SkipTask(ctx)
		return
	}

	for _, rule := range rules {
		if rule.SnoozedUntil != nil && rule.SnoozedUntil.After(time.Now()) {
			continue
		}

		perSeries := isPerSeriesRule(rule.RuleType, rule.Config)
		cooldown := models.CooldownDuration(rule.CooldownMinutes)
		if !statefulRuleTypes[rule.RuleType] && !perSeries && models.CoolingDown(rule.LastFiredAt, cooldown, time.Now()) {
			continue
		}

		evaluator, ok := polledEvaluators[rule.RuleType]
		if !ok {
			continue
		}

		nr := &models.NotificationRule{
			Id:              rule.Id,
			ProjectId:       rule.ProjectId,
			ChannelId:       rule.ChannelId,
			Name:            rule.Name,
			RuleType:        rule.RuleType,
			Config:          rule.Config,
			Enabled:         rule.Enabled,
			CooldownMinutes: rule.CooldownMinutes,
			SnoozedUntil:    rule.SnoozedUntil,
			CreatedBy:       rule.CreatedBy,
			CreatedAt:       rule.CreatedAt,
			UpdatedAt:       rule.UpdatedAt,
		}
		result, err := evaluator(ctx, nr, rule.ProjectId)
		if err != nil {
			traceway.CaptureExceptionContext(ctx, fmt.Errorf("notification evaluator error (rule=%d, type=%s): %w", rule.Id, rule.RuleType, err))
			continue
		}

		if result == nil || result.seriesCommitted {
			continue
		}
		if result.Recovered {
			dispatch(ctx, rule, []Message{result.Message})
			continue
		}
		if result.Fired {
			messages := result.Messages
			if len(messages) == 0 {
				messages = []Message{result.Message}
			}
			guards := []dispatchGuard{unchangedRule(rule)}
			if !perSeries {
				guards = append(guards, claimCooldown(rule, ""))
			}
			if result.guard != nil {
				guards = append(guards, result.guard)
			}
			if !dispatch(ctx, rule, messages, guards...) && statefulRuleTypes[rule.RuleType] {
				rollBackRuleState(ctx, rule.Id)
			}
		}
	}
}
