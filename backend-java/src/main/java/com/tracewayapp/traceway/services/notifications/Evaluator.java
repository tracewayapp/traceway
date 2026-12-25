package com.tracewayapp.traceway.services.notifications;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.models.notifications.NotificationMessage;
import com.tracewayapp.traceway.models.notifications.NotificationRuleWithChannel;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.repositories.telemetry.FiredNotificationRepository;
import com.tracewayapp.traceway.repositories.transactional.NotificationRuleRepository;
import com.tracewayapp.traceway.repositories.transactional.OutboxRepository;
import com.tracewayapp.traceway.util.Worker;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Service;

/** Polls the threshold rules and keeps the cooldowns. */
@Service
public class Evaluator {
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

    public void start(Duration poll) {
        Log.info("Starting notification evaluator");
        seedCooldowns();
        purge.start(Duration.ofMinutes(10));
        worker.start(poll);
    }

    public void stop() {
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
            cooldowns.seed(db.transaction(() -> outboxRepository.lastEnqueuedPerRule()));
        } catch (RuntimeException e) {
            Log.error("failed to seed notification cooldowns from outbox", e);
        }
    }

    void evaluate() {
        List<NotificationRuleWithChannel> rules;
        try {
            rules = db.transaction(() -> notificationRuleRepository.findEnabledPolledRules());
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
            boolean ownCooldown = stateful || MetricSeries.isPerSeries(rule.ruleType(), rule.config());
            if (type == null || rule.snoozed(Instant.now())
                    || (!ownCooldown && !cooldowns.canFire(rule.id(), rule.cooldownMinutes()))) {
                continue;
            }
            EvalResult result;
            try {
                result = type.evaluate(rule.rule(), rule.projectId());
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
