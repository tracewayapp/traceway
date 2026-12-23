package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.alerting.AlertModels.NotificationRule;
import com.tracewayapp.traceway.alerting.AlertModels.NotificationRuleWithChannel;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.outbox.OutboxRepository;
import com.tracewayapp.traceway.util.Worker;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/** {@code notifications.StartEvaluator}: polls the threshold rules and keeps the cooldowns. */
final class Evaluator {
    private Evaluator() {}

    private static final Worker WORKER = new Worker("notifications.evaluate",
            () -> Monitoring.runTask("notifications.evaluate", Evaluator::evaluate));
    private static final Worker PURGE = new Worker("notifications.purge", () -> Cooldowns.purge(Duration.ofHours(24)));

    static void start(Duration poll) {
        Log.logf("Starting notification evaluator");
        seedCooldowns();
        PURGE.start(Duration.ofMinutes(10));
        WORKER.start(poll);
    }

    static void stop() {
        WORKER.stop();
        PURGE.stop();
    }

    private static void seedCooldowns() {
        try {
            Cooldowns.seed(FiredNotificationRepository.get().findLastFiredPerRule());
        } catch (RuntimeException e) {
            Log.error("failed to seed notification cooldowns", e);
        }
        // History rows are written once an outcome is final, so a crash in between would let the rule fire again at boot
        // while its outbox row still exists.
        try {
            Cooldowns.seed(Db.transaction(tx -> OutboxRepository.get().lastEnqueuedPerRule(tx)));
        } catch (RuntimeException e) {
            Log.error("failed to seed notification cooldowns from outbox", e);
        }
    }

    static void evaluate() {
        List<NotificationRuleWithChannel> rules;
        try {
            rules = Db.transaction(tx -> NotificationRuleRepository.get().findEnabledPolledRules(tx));
        } catch (RuntimeException e) {
            Log.errorOnSpan("failed to load polled notification rules", e);
            return;
        }
        if (rules.isEmpty()) {
            Monitoring.skipTask();
            return;
        }
        for (NotificationRuleWithChannel rule : rules) {
            boolean stateful = SloRules.TYPES.contains(rule.ruleType());
            PolledRules.Rule type = PolledRules.TYPES.get(rule.ruleType());
            if (type == null || rule.snoozed(Instant.now()) || (!stateful && !MetricSeries.isPerSeries(rule.ruleType(), rule.config())
                    && !Cooldowns.canFire(rule.id(), rule.cooldownMinutes()))) {
                continue;
            }
            EvalResult result;
            try {
                result = type.evaluate(new NotificationRule(rule.id(), rule.projectId(), rule.channelId(), rule.name(),
                        rule.ruleType(), rule.config(), rule.enabled(), rule.cooldownMinutes(), rule.severity(),
                        rule.snoozedUntil(), rule.createdBy(), rule.createdAt(), rule.updatedAt()), rule.projectId());
            } catch (Exception e) {
                Log.errorOnSpan("notification evaluator error (rule=" + rule.id() + ", type=" + rule.ruleType() + ")", e);
                continue;
            }
            if (result.recovered() != null) {
                SloRules.sendRecovery(rule, result.recovered());
            }
            for (NotificationMessage msg : result.messages()) {
                if (!Dispatch.dispatch(rule, msg) && stateful) {
                    SloRules.rollBack(rule.id());
                }
            }
        }
    }
}
