package com.tracewayapp.traceway.services.notifications;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.models.notifications.NotificationMessage;
import com.tracewayapp.traceway.models.notifications.NotificationRule;
import com.tracewayapp.traceway.models.notifications.NotificationRuleState;
import com.tracewayapp.traceway.models.notifications.NotificationRuleWithChannel;
import com.tracewayapp.traceway.models.notifications.RuleType;
import com.tracewayapp.traceway.repositories.transactional.NotificationRuleStateRepository;
import com.tracewayapp.traceway.services.oncall.Pager;
import com.tracewayapp.traceway.util.TextFormat;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** Burn rate and budget rules, whose firing state lives in {@code notification_rule_states}. */
@Service
class SloRules {
    static final Set<String> TYPES = Set.of(RuleType.SLO_BURN_RATE, RuleType.SLO_BUDGET_CONSUMED);

    private final SloAlertSource sloAlertSource;
    private final ProjectNames projectNames;
    private final NotificationRuleStateRepository notificationRuleStateRepository;
    private final Cooldowns cooldowns;
    private final Dispatch dispatch;
    private final Db db;
    private final Pager pager;

    SloRules(SloAlertSource sloAlertSource, ProjectNames projectNames,
            NotificationRuleStateRepository notificationRuleStateRepository, Cooldowns cooldowns, Dispatch dispatch, Db db,
            Pager pager) {
        this.sloAlertSource = sloAlertSource;
        this.projectNames = projectNames;
        this.notificationRuleStateRepository = notificationRuleStateRepository;
        this.cooldowns = cooldowns;
        this.dispatch = dispatch;
        this.db = db;
        this.pager = pager;
    }

    private record BurnConfig(long sloId, long longWindowMinutes, long shortWindowMinutes, double burnRateThreshold) {}

    private record BudgetConfig(long sloId, double consumedPercent) {}

    private enum Change { NONE, FIRE, RECOVER }

    EvalResult burnRate(NotificationRule rule, UUID projectId) throws Exception {
        BurnConfig cfg = RuleConfig.read(rule.config(), BurnConfig.class, RuleType.SLO_BURN_RATE);
        double threshold = cfg.burnRateThreshold <= 0 ? 14.4 : cfg.burnRateThreshold;
        SloAlertSource.Slo slo = load(cfg.sloId, projectId);
        Instant now = Instant.now();
        if (!slo.enabled()) {
            return recoverDisabled(rule, slo, projectId, now);
        }
        if (slo.lastBucketAt() == null) {
            return EvalResult.NOTHING;
        }
        long longMinutes = aligned(cfg.longWindowMinutes <= 0 ? 60 : cfg.longWindowMinutes, slo.bucketMinutes());
        long shortMinutes = aligned(cfg.shortWindowMinutes <= 0 ? 5 : cfg.shortWindowMinutes, slo.bucketMinutes());
        SloAlertSource.Sums longSums = sloAlertSource.windowSums(slo, Minutes.of(longMinutes), now);
        SloAlertSource.Sums shortSums = sloAlertSource.windowSums(slo, Minutes.of(shortMinutes), now);
        double longBurn = burn(longSums, slo);
        double shortBurn = burn(shortSums, slo);
        boolean met = longSums.total() > 0 && longBurn >= threshold && shortBurn >= threshold;
        boolean clear = longBurn < threshold || shortBurn < threshold;
        return switch (transition(rule, met, clear, now)) {
            case FIRE -> EvalResult.fired(Messages.sloBurnRate(slo, longBurn, shortBurn, longMinutes, shortMinutes, threshold,
                    projectNames.of(projectId))).ifUnscheduled(_ -> rollBack(rule.id()));
            case RECOVER -> EvalResult.recovered(Messages.sloRecovered(slo, "The burn rate is back to " + rate(longBurn)
                    + " over the last " + windowLabel(longMinutes) + " and " + rate(shortBurn) + " over the last "
                    + windowLabel(shortMinutes) + " (threshold " + rate(threshold) + ").", projectNames.of(projectId)));
            case NONE -> EvalResult.NOTHING;
        };
    }

    EvalResult budgetConsumed(NotificationRule rule, UUID projectId) throws Exception {
        BudgetConfig cfg = RuleConfig.read(rule.config(), BudgetConfig.class, RuleType.SLO_BUDGET_CONSUMED);
        double threshold = cfg.consumedPercent <= 0 ? 80 : cfg.consumedPercent;
        SloAlertSource.Slo slo = load(cfg.sloId, projectId);
        Instant now = Instant.now();
        if (!slo.enabled()) {
            return recoverDisabled(rule, slo, projectId, now);
        }
        if (slo.lastBucketAt() == null) {
            return EvalResult.NOTHING;
        }
        boolean known = slo.budgetRemaining() != null;
        double consumed = known ? 100 - slo.budgetRemaining() : 0;
        return switch (transition(rule, known && consumed >= threshold, !known || consumed < threshold, now)) {
            case FIRE -> EvalResult.fired(Messages.sloBudgetConsumed(slo, consumed, threshold, projectNames.of(projectId)))
                    .ifUnscheduled(_ -> rollBack(rule.id()));
            case RECOVER -> EvalResult.recovered(Messages.sloRecovered(slo, known
                    ? TextFormat.fixed(consumed, 1) + "% of the " + slo.windowDays() + "-day error budget is consumed, below the "
                            + TextFormat.fixed(threshold, 0) + "% line again."
                    : "The SLO has no data in its " + slo.windowDays() + "-day window.", projectNames.of(projectId)));
            case NONE -> EvalResult.NOTHING;
        };
    }

    /** An id past the column's range names no SLO. */
    Optional<SloAlertSource.Slo> find(long sloId, UUID projectId) {
        return sloId != (int) sloId ? Optional.empty() : sloAlertSource.find((int) sloId, projectId);
    }

    private SloAlertSource.Slo load(long sloId, UUID projectId) throws Exception {
        Optional<SloAlertSource.Slo> slo = db.transaction(() -> find(sloId, projectId));
        return slo.orElseThrow(() -> new Exception("SLO " + sloId + " not found in project"));
    }

    /** How many times faster than allowed the budget is spent. */
    private static double burn(SloAlertSource.Sums sums, SloAlertSource.Slo slo) {
        double target = slo.targetPercent() / 100;
        return sums.total() <= 0 || target >= 1 ? 0 : (double) (sums.total() - sums.good()) / sums.total() / (1 - target);
    }

    private static String rate(double burn) {
        return TextFormat.fixed(burn, 1) + "x";
    }

    /** Rounds a window up to whole slices of the SLO. */
    static long aligned(long minutes, int bucketMinutes) {
        return bucketMinutes <= 1 ? minutes : (minutes + bucketMinutes - 1) / bucketMinutes * bucketMinutes;
    }

    private EvalResult recoverDisabled(NotificationRule rule, SloAlertSource.Slo slo, UUID projectId, Instant now) {
        return transition(rule, false, true, now) == Change.RECOVER
                ? EvalResult.recovered(Messages.sloRecovered(slo, "The SLO was disabled.", projectNames.of(projectId)))
                : EvalResult.NOTHING;
    }

    private Change transition(NotificationRule rule, boolean met, boolean clear, Instant now) {
        NotificationRuleStateRepository repo = notificationRuleStateRepository;
        boolean firing = db.transaction(() -> repo.find(rule.id())).map(NotificationRuleState::firing).orElse(false);
        Change change;
        if (!firing && met && cooldowns.canFire(rule.id(), rule.cooldownMinutes())) {
            change = Change.FIRE;
        } else if (firing && clear) {
            change = Change.RECOVER;
        } else {
            return Change.NONE;
        }
        return db.transaction(() -> repo.transition(rule.id(), change == Change.FIRE, now)) ? change : Change.NONE;
    }

    /** An alert that could not be scheduled must fire again at the next evaluation. */
    private void rollBack(int ruleId) {
        try {
            db.transaction(() -> notificationRuleStateRepository.transition(ruleId, false, Instant.now()));
        } catch (RuntimeException e) {
            Log.error("failed to roll back the state of rule " + ruleId + " after a failed send", e);
        }
    }

    void sendRecovery(NotificationRuleWithChannel rule, NotificationMessage msg) {
        if (!rule.opensPages()) {
            dispatch.dispatch(rule, msg);
            return;
        }
        try {
            pager.resolveRulePage(rule.id(), msg.dedupToken());
        } catch (RuntimeException e) {
            Log.error("failed to auto-resolve page for recovered rule " + rule.id(), e);
        }
    }

    static String windowLabel(long minutes) {
        if (minutes % 1440 == 0) {
            return minutes / 1440 + "d";
        }
        return minutes % 60 == 0 ? minutes / 60 + "h" : minutes + "m";
    }
}
