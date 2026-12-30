package notifications

import (
	"context"
	"database/sql"
	"encoding/json"
	"fmt"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
	"github.com/tracewayapp/traceway/backend/v2/app/slo"
)

var statefulRuleTypes = map[string]bool{
	"slo_burn_rate":       true,
	"slo_budget_consumed": true,
}

const (
	defaultBurnLongWindowMinutes  = 60
	defaultBurnShortWindowMinutes = 5
	defaultBurnRateThreshold      = 14.4
	defaultBudgetConsumedPercent  = 80
)

func SLODedupToken(sloId int) string {
	return fmt.Sprintf("slo:%d", sloId)
}

type sloBurnRateConfig struct {
	SloId              int     `json:"sloId"`
	LongWindowMinutes  int     `json:"longWindowMinutes"`
	ShortWindowMinutes int     `json:"shortWindowMinutes"`
	BurnRateThreshold  float64 `json:"burnRateThreshold"`
}

type sloBudgetConsumedConfig struct {
	SloId           int     `json:"sloId"`
	ConsumedPercent float64 `json:"consumedPercent"`
}

func loadRuleSLO(ctx context.Context, sloId int, projectId uuid.UUID) (*models.SLO, error) {
	entity, err := db.ExecuteTransactionContext(ctx, func(tx *sql.Tx) (*models.SLO, error) {
		return transactional.SLORepository.FindByIdForProject(tx, sloId, projectId)
	})
	if err != nil {
		return nil, err
	}
	if entity == nil {
		return nil, fmt.Errorf("SLO %d not found in project", sloId)
	}
	return entity, nil
}

func evaluateSLOBurnRate(ctx context.Context, rule *models.NotificationRule, projectId uuid.UUID) (*EvalResult, error) {
	var cfg sloBurnRateConfig
	if err := json.Unmarshal(rule.Config, &cfg); err != nil {
		return nil, fmt.Errorf("invalid slo_burn_rate config: %w", err)
	}
	if cfg.LongWindowMinutes <= 0 {
		cfg.LongWindowMinutes = defaultBurnLongWindowMinutes
	}
	if cfg.ShortWindowMinutes <= 0 {
		cfg.ShortWindowMinutes = defaultBurnShortWindowMinutes
	}
	if cfg.BurnRateThreshold <= 0 {
		cfg.BurnRateThreshold = defaultBurnRateThreshold
	}
	state, err := loadRuleState(ctx, rule.Id)
	if err != nil {
		return nil, err
	}
	entity, err := loadRuleSLO(ctx, cfg.SloId, projectId)
	if err != nil {
		return nil, err
	}
	now := time.Now().UTC()
	if !entity.Enabled {
		return recoverDisabledSLO(ctx, rule, state, entity, projectId, now), nil
	}
	if entity.LastBucketAt == nil {
		return &EvalResult{}, nil
	}
	cfg.LongWindowMinutes = sliceAligned(cfg.LongWindowMinutes, entity.BucketMinutes)
	cfg.ShortWindowMinutes = sliceAligned(cfg.ShortWindowMinutes, entity.BucketMinutes)

	long, err := slo.WindowSums(ctx, entity, time.Duration(cfg.LongWindowMinutes)*time.Minute, now)
	if err != nil {
		return nil, err
	}
	short, err := slo.WindowSums(ctx, entity, time.Duration(cfg.ShortWindowMinutes)*time.Minute, now)
	if err != nil {
		return nil, err
	}
	target := entity.Target()
	longBurn := slo.BurnRate(long, target)
	shortBurn := slo.BurnRate(short, target)
	met := long.Total > 0 && longBurn >= cfg.BurnRateThreshold && shortBurn >= cfg.BurnRateThreshold
	clear := longBurn < cfg.BurnRateThreshold || shortBurn < cfg.BurnRateThreshold

	fire, recover := nextRuleState(rule, state, met, clear)
	switch {
	case fire:
		return &EvalResult{Fired: true, Message: buildSLOBurnRateMessage(entity, longBurn, shortBurn, cfg.LongWindowMinutes, cfg.ShortWindowMinutes, cfg.BurnRateThreshold, getProjectName(ctx, projectId)), guard: transitionRule(rule.Id, state, true, now)}, nil
	case recover:
		detail := fmt.Sprintf("The burn rate is back to %.1fx over the last %s and %.1fx over the last %s (threshold %.1fx).", longBurn, windowLabel(cfg.LongWindowMinutes), shortBurn, windowLabel(cfg.ShortWindowMinutes), cfg.BurnRateThreshold)
		return &EvalResult{Recovered: true, Message: buildSLORecoveredMessage(entity, detail, getProjectName(ctx, projectId)), guard: transitionRule(rule.Id, state, false, now)}, nil
	}
	return &EvalResult{}, nil
}

func evaluateSLOBudgetConsumed(ctx context.Context, rule *models.NotificationRule, projectId uuid.UUID) (*EvalResult, error) {
	var cfg sloBudgetConsumedConfig
	if err := json.Unmarshal(rule.Config, &cfg); err != nil {
		return nil, fmt.Errorf("invalid slo_budget_consumed config: %w", err)
	}
	if cfg.ConsumedPercent <= 0 {
		cfg.ConsumedPercent = defaultBudgetConsumedPercent
	}
	state, err := loadRuleState(ctx, rule.Id)
	if err != nil {
		return nil, err
	}
	entity, err := loadRuleSLO(ctx, cfg.SloId, projectId)
	if err != nil {
		return nil, err
	}
	now := time.Now().UTC()
	if !entity.Enabled {
		return recoverDisabledSLO(ctx, rule, state, entity, projectId, now), nil
	}
	if entity.LastBucketAt == nil {
		return &EvalResult{}, nil
	}

	ok := entity.BudgetRemaining != nil
	consumed := 0.0
	if ok {
		consumed = 100 - *entity.BudgetRemaining
	}
	met := ok && consumed >= cfg.ConsumedPercent
	clear := !ok || consumed < cfg.ConsumedPercent

	fire, recover := nextRuleState(rule, state, met, clear)
	switch {
	case fire:
		return &EvalResult{Fired: true, Message: buildSLOBudgetConsumedMessage(entity, consumed, cfg.ConsumedPercent, getProjectName(ctx, projectId)), guard: transitionRule(rule.Id, state, true, now)}, nil
	case recover:
		detail := fmt.Sprintf("%.1f%% of the %d-day error budget is consumed, below the %.0f%% line again.", consumed, entity.WindowDays, cfg.ConsumedPercent)
		if !ok {
			detail = fmt.Sprintf("The SLO has no data in its %d-day window.", entity.WindowDays)
		}
		return &EvalResult{Recovered: true, Message: buildSLORecoveredMessage(entity, detail, getProjectName(ctx, projectId)), guard: transitionRule(rule.Id, state, false, now)}, nil
	}
	return &EvalResult{}, nil
}

func sliceAligned(minutes, bucketMinutes int) int {
	if bucketMinutes <= 1 {
		return minutes
	}
	return (minutes + bucketMinutes - 1) / bucketMinutes * bucketMinutes
}

func recoverDisabledSLO(ctx context.Context, rule *models.NotificationRule, state models.NotificationRuleState, entity *models.SLO, projectId uuid.UUID, now time.Time) *EvalResult {
	if !state.Firing {
		return &EvalResult{}
	}
	return &EvalResult{Recovered: true, Message: buildSLORecoveredMessage(entity, "The SLO was disabled.", getProjectName(ctx, projectId)), guard: transitionRule(rule.Id, state, false, now)}
}

func nextRuleState(rule *models.NotificationRule, state models.NotificationRuleState, met, clear bool) (fire, recover bool) {
	if state.Firing {
		return false, clear
	}
	return met && cooldowns.canFire(rule.Id, rule.CooldownMinutes), false
}

func transitionRule(ruleId int, loaded models.NotificationRuleState, firing bool, now time.Time) dispatchGuard {
	return func(tx *sql.Tx, _ evaluatedRule) (bool, error) {
		return transactional.NotificationRuleStateRepository.Transition(tx, ruleId, loaded, firing, now)
	}
}

func windowLabel(minutes int) string {
	switch {
	case minutes%1440 == 0:
		return fmt.Sprintf("%dd", minutes/1440)
	case minutes%60 == 0:
		return fmt.Sprintf("%dh", minutes/60)
	}
	return fmt.Sprintf("%dm", minutes)
}
