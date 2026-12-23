package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.alerting.AlertModels.NotificationRule;
import com.tracewayapp.traceway.alerting.AlertModels.NotificationRuleState;
import com.tracewayapp.traceway.alerting.AlertModels.NotificationRuleWithChannel;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.oncall.Pager;
import com.tracewayapp.traceway.util.GoFormat;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.jdbi.v3.core.Handle;

/** {@code slo_rules.go}: burn rate and budget rules, whose firing state lives in {@code notification_rule_states}. */
final class SloRules {
    private SloRules() {}

    static final Set<String> TYPES = Set.of("slo_burn_rate", "slo_budget_consumed");

    private record BurnConfig(long sloId, long longWindowMinutes, long shortWindowMinutes, double burnRateThreshold) {}

    private record BudgetConfig(long sloId, double consumedPercent) {}

    private enum Change { NONE, FIRE, RECOVER }

    static EvalResult burnRate(NotificationRule rule, UUID projectId) throws Exception {
        BurnConfig cfg = PolledRules.config(rule.config(), BurnConfig.class, "slo_burn_rate");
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
        SloAlertSource.Sums longSums = SloAlertSource.current().windowSums(slo, Minutes.of(longMinutes), now);
        SloAlertSource.Sums shortSums = SloAlertSource.current().windowSums(slo, Minutes.of(shortMinutes), now);
        double longBurn = burn(longSums, slo);
        double shortBurn = burn(shortSums, slo);
        boolean met = longSums.total() > 0 && longBurn >= threshold && shortBurn >= threshold;
        boolean clear = longBurn < threshold || shortBurn < threshold;
        return switch (transition(rule, met, clear, now)) {
            case FIRE -> EvalResult.fired(Messages.sloBurnRate(slo, longBurn, shortBurn, longMinutes, shortMinutes, threshold,
                    PolledRules.projectName(projectId)));
            case RECOVER -> EvalResult.recovered(Messages.sloRecovered(slo, "The burn rate is back to " + rate(longBurn)
                    + " over the last " + windowLabel(longMinutes) + " and " + rate(shortBurn) + " over the last "
                    + windowLabel(shortMinutes) + " (threshold " + rate(threshold) + ").", PolledRules.projectName(projectId)));
            case NONE -> EvalResult.NOTHING;
        };
    }

    static EvalResult budgetConsumed(NotificationRule rule, UUID projectId) throws Exception {
        BudgetConfig cfg = PolledRules.config(rule.config(), BudgetConfig.class, "slo_budget_consumed");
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
            case FIRE -> EvalResult.fired(Messages.sloBudgetConsumed(slo, consumed, threshold, PolledRules.projectName(projectId)));
            case RECOVER -> EvalResult.recovered(Messages.sloRecovered(slo, known
                    ? GoFormat.fixed(consumed, 1) + "% of the " + slo.windowDays() + "-day error budget is consumed, below the "
                            + GoFormat.fixed(threshold, 0) + "% line again."
                    : "The SLO has no data in its " + slo.windowDays() + "-day window.", PolledRules.projectName(projectId)));
            case NONE -> EvalResult.NOTHING;
        };
    }

    /** An id past the column's range names no SLO. */
    static Optional<SloAlertSource.Slo> find(Handle tx, long sloId, UUID projectId) {
        return sloId != (int) sloId ? Optional.empty() : SloAlertSource.current().find(tx, (int) sloId, projectId);
    }

    private static SloAlertSource.Slo load(long sloId, UUID projectId) throws Exception {
        Optional<SloAlertSource.Slo> slo = Db.transaction(tx -> find(tx, sloId, projectId));
        return slo.orElseThrow(() -> new Exception("SLO " + sloId + " not found in project"));
    }

    /** {@code slo.BurnRate}: how many times faster than allowed the budget is spent. */
    private static double burn(SloAlertSource.Sums sums, SloAlertSource.Slo slo) {
        double target = slo.targetPercent() / 100;
        return sums.total() <= 0 || target >= 1 ? 0 : (double) (sums.total() - sums.good()) / sums.total() / (1 - target);
    }

    private static String rate(double burn) {
        return GoFormat.fixed(burn, 1) + "x";
    }

    /** Rounds a window up to whole slices of the SLO. */
    static long aligned(long minutes, int bucketMinutes) {
        return bucketMinutes <= 1 ? minutes : (minutes + bucketMinutes - 1) / bucketMinutes * bucketMinutes;
    }

    private static EvalResult recoverDisabled(NotificationRule rule, SloAlertSource.Slo slo, UUID projectId, Instant now) {
        return transition(rule, false, true, now) == Change.RECOVER
                ? EvalResult.recovered(Messages.sloRecovered(slo, "The SLO was disabled.", PolledRules.projectName(projectId)))
                : EvalResult.NOTHING;
    }

    private static Change transition(NotificationRule rule, boolean met, boolean clear, Instant now) {
        NotificationRuleStateRepository repo = NotificationRuleStateRepository.get();
        boolean firing = Db.transaction(tx -> repo.find(tx, rule.id())).map(NotificationRuleState::firing).orElse(false);
        Change change;
        if (!firing && met && Cooldowns.canFire(rule.id(), rule.cooldownMinutes())) {
            change = Change.FIRE;
        } else if (firing && clear) {
            change = Change.RECOVER;
        } else {
            return Change.NONE;
        }
        return Db.transaction(tx -> repo.transition(tx, rule.id(), change == Change.FIRE, now)) ? change : Change.NONE;
    }

    /** An alert that could not be scheduled must fire again at the next evaluation. */
    static void rollBack(int ruleId) {
        try {
            Db.transaction(tx -> NotificationRuleStateRepository.get().transition(tx, ruleId, false, Instant.now()));
        } catch (RuntimeException e) {
            Log.error("failed to roll back the state of rule " + ruleId + " after a failed send", e);
        }
    }

    static void sendRecovery(NotificationRuleWithChannel rule, NotificationMessage msg) {
        if (!rule.channelType().equals(Dispatch.ESCALATION)) {
            Dispatch.dispatch(rule, msg);
            return;
        }
        try {
            Pager.resolveRulePage(rule.id(), msg.dedupToken());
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
