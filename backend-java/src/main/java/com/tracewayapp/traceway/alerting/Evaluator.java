package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.alerting.AlertModels.NotificationRule;
import com.tracewayapp.traceway.alerting.AlertModels.NotificationRuleWithChannel;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.outbox.OutboxRepository;
import com.tracewayapp.traceway.util.Worker;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/** {@code notifications.StartEvaluator}: polls the threshold rules and keeps the cooldowns. */
@Singleton
final class Evaluator {
    private final Cooldowns cooldowns;
    private final FiredNotificationRepository firedNotificationRepository;
    private final OutboxRepository outboxRepository;
    private final NotificationRuleRepository notificationRuleRepository;
    private final Dispatch dispatch;
    private final Db db;
    private final SloRules sloRules;
    private final PolledRules polledRules;
    private final Worker worker = new Worker("notifications.evaluate",
            () -> Monitoring.runTask("notifications.evaluate", this::evaluate));
    private final Worker purge;

    @Inject
    Evaluator(Cooldowns cooldowns, FiredNotificationRepository firedNotificationRepository, OutboxRepository outboxRepository,
            NotificationRuleRepository notificationRuleRepository, Dispatch dispatch, Db db, SloRules sloRules,
            PolledRules polledRules) {
        this.cooldowns = cooldowns;
        this.firedNotificationRepository = firedNotificationRepository;
        this.outboxRepository = outboxRepository;
        this.notificationRuleRepository = notificationRuleRepository;
        this.dispatch = dispatch;
        this.db = db;
        this.sloRules = sloRules;
        this.polledRules = polledRules;
        purge = new Worker("notifications.purge", () -> cooldowns.purge(Duration.ofHours(24)));
    }

    void start(Duration poll) {
        Log.logf("Starting notification evaluator");
        seedCooldowns();
        purge.start(Duration.ofMinutes(10));
        worker.start(poll);
    }

    void stop() {
        worker.stop();
        purge.stop();
    }

    private void seedCooldowns() {
        try {
            cooldowns.seed(firedNotificationRepository.findLastFiredPerRule());
        } catch (RuntimeException e) {
            Log.error("failed to seed notification cooldowns", e);
        }
        // History rows are written once an outcome is final, so a crash in between would let the rule fire again at boot
        // while its outbox row still exists.
        try {
            cooldowns.seed(db.transaction(tx -> outboxRepository.lastEnqueuedPerRule(tx)));
        } catch (RuntimeException e) {
            Log.error("failed to seed notification cooldowns from outbox", e);
        }
    }

    void evaluate() {
        List<NotificationRuleWithChannel> rules;
        try {
            rules = db.transaction(tx -> notificationRuleRepository.findEnabledPolledRules(tx));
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
            PolledRules.Rule type = polledRules.types.get(rule.ruleType());
            if (type == null || rule.snoozed(Instant.now()) || (!stateful && !MetricSeries.isPerSeries(rule.ruleType(), rule.config())
                    && !cooldowns.canFire(rule.id(), rule.cooldownMinutes()))) {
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
                sloRules.sendRecovery(rule, result.recovered());
            }
            for (NotificationMessage msg : result.messages()) {
                if (!dispatch.dispatch(rule, msg) && stateful) {
                    sloRules.rollBack(rule.id());
                }
            }
        }
    }
}
