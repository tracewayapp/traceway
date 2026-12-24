package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.alerting.AlertModels.NotificationRule;
import com.tracewayapp.traceway.alerting.AlertModels.NotificationRuleFiring;
import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.oncall.Pager;
import com.tracewayapp.traceway.util.GoFormat;
import com.tracewayapp.traceway.util.GoStrings;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import org.jdbi.v3.core.Handle;

/** {@code notification_rule.controller.go}. */
@Singleton
final class NotificationRuleController {
    private static final Set<String> TYPES = Set.of("error_rate_threshold", "endpoint_p95_threshold",
            "endpoint_p99_threshold", "apdex_drop", "metric_threshold", "metric_release_regression", "no_data",
            "error_count_threshold", "task_duration_threshold", "task_failure_rate", "throughput_drop", "endpoint_error_rate",
            "new_error", "error_regression", "impact_score_critical", "impact_score_high", "impact_score_medium",
            "ai_trace_cost", "ai_conversation_cost", "ai_flagged_content", "check_down", "slo_burn_rate", "slo_budget_consumed");
    private static final Set<String> SEVERITIES = Set.of("", "critical", "warning", "info");
    private static final int DEFAULT_COOLDOWN_MINUTES = 15;

    private final NotificationRuleRepository notificationRuleRepository;
    private final Cooldowns cooldowns;
    private final NotificationRuleStateRepository notificationRuleStateRepository;
    private final NotificationChannelController notificationChannelController;
    private final NotificationRuleFiringRepository notificationRuleFiringRepository;
    private final Pager pager;
    private final RuleConfigs ruleConfigs;

    @Inject
    NotificationRuleController(NotificationRuleRepository notificationRuleRepository, Cooldowns cooldowns,
            NotificationRuleStateRepository notificationRuleStateRepository,
            NotificationChannelController notificationChannelController,
            NotificationRuleFiringRepository notificationRuleFiringRepository, Pager pager, RuleConfigs ruleConfigs) {
        this.notificationRuleRepository = notificationRuleRepository;
        this.cooldowns = cooldowns;
        this.notificationRuleStateRepository = notificationRuleStateRepository;
        this.notificationChannelController = notificationChannelController;
        this.notificationRuleFiringRepository = notificationRuleFiringRepository;
        this.pager = pager;
        this.ruleConfigs = ruleConfigs;
    }

    record Request(int channelId, String name, String ruleType, RawJson config, long cooldownMinutes, String severity) {}

    record ToggleRequest(Boolean enabled) {}

    record SnoozeRequest(int durationMinutes) {}

    void list(Ctx c) {
        c.json(200, GoJson.h("rules",
                notificationRuleRepository.findByProjectWithChannel(Db.tx(c), AuthContext.projectId(c))));
    }

    void create(Ctx c) {
        Request r = bind(c);
        if (r == null || rejected(c, r)) {
            return;
        }
        int userId = AuthContext.userId(c);
        Instant now = Instant.now();
        NotificationRule rule = new NotificationRule(0, AuthContext.projectId(c), r.channelId, r.name, r.ruleType, r.config,
                true, r.cooldownMinutes, r.severity, null, userId > 0 ? userId : null, now, now);
        int id = notificationRuleRepository.create(Db.tx(c), rule);
        c.json(201, new NotificationRule(id, rule.projectId(), rule.channelId(), rule.name(), rule.ruleType(), rule.config(),
                true, rule.cooldownMinutes(), rule.severity(), null, rule.createdBy(), now, now));
    }

    void update(Ctx c) {
        Integer id = id(c);
        Request r = id == null ? null : bind(c);
        if (r == null) {
            return;
        }
        Handle tx = Db.tx(c);
        NotificationRule existing = find(c, id, true);
        if (existing == null) {
            c.json(404, GoJson.error("rule not found"));
            return;
        }
        if (rejected(c, r)) {
            return;
        }
        // What fired under the old condition says nothing about the new one.
        boolean conditionChanged = !existing.ruleType().equals(r.ruleType) || existing.channelId() != r.channelId
                || !RawJson.sameValue(existing.config(), r.config);
        if (conditionChanged) {
            resolvePages(tx, existing);
        }
        NotificationRule rule = new NotificationRule(existing.id(), existing.projectId(), r.channelId, r.name, r.ruleType,
                r.config, existing.enabled(), r.cooldownMinutes, r.severity, existing.snoozedUntil(), existing.createdBy(),
                existing.createdAt(), Instant.now());
        notificationRuleRepository.update(tx, rule);
        if (conditionChanged) {
            cooldowns.clearRule(id);
            notificationRuleStateRepository.delete(tx, id);
        }
        c.json(200, rule);
    }

    void delete(Ctx c) {
        Integer id = id(c);
        if (id == null) {
            return;
        }
        NotificationRule existing = find(c, id, true);
        if (existing != null) {
            Handle tx = Db.tx(c);
            resolvePages(tx, existing);
            notificationRuleRepository.delete(tx, id);
            cooldowns.clearRule(id);
        }
        c.json(200, GoJson.h("deleted", true));
    }

    /** Sets {@code enabled} when the body names it, else flips the rule. */
    void toggle(Ctx c) throws Exception {
        Integer id = id(c);
        if (id == null) {
            return;
        }
        NotificationRule existing = find(c, id, true);
        if (existing == null) {
            c.json(404, GoJson.error("rule not found"));
            return;
        }
        ToggleRequest request = c.bodyEmpty() ? new ToggleRequest(null)
                : Bodies.bind(c, ToggleRequest.class, "Invalid request body");
        if (request == null) {
            return;
        }
        boolean enabled = request.enabled == null ? !existing.enabled() : request.enabled;
        Handle tx = Db.tx(c);
        if (!enabled) {
            resolvePages(tx, existing);
        }
        notificationRuleRepository.updateEnabled(tx, id, enabled);
        c.json(200, existing.withEnabled(enabled));
    }

    void snooze(Ctx c) {
        Integer id = id(c);
        SnoozeRequest request = id == null ? null : Bodies.bind(c, SnoozeRequest.class, "Invalid request body");
        if (request == null) {
            return;
        }
        NotificationRule existing = find(c, id, false);
        if (existing == null) {
            c.json(404, GoJson.error("rule not found"));
            return;
        }
        Instant until = request.durationMinutes > 0 ? Instant.now().plus(Duration.ofMinutes(request.durationMinutes)) : null;
        notificationRuleRepository.updateSnoozedUntil(Db.tx(c), id, until);
        c.json(200, existing.withSnoozedUntil(until));
    }

    private static Integer id(Ctx c) {
        Integer id = GoFormat.atoi(c.param("id"));
        if (id == null) {
            c.json(400, GoJson.error("Invalid rule id"));
        }
        return id;
    }

    private NotificationRule find(Ctx c, int id, boolean lock) {
        NotificationRuleRepository repo = notificationRuleRepository;
        return (lock ? repo.findByIdForUpdate(Db.tx(c), id) : repo.findById(Db.tx(c), id))
                .filter(r -> r.projectId().equals(AuthContext.projectId(c))).orElse(null);
    }

    /** The request with its plain fields checked, or null when it was answered. */
    private static Request bind(Ctx c) {
        Request r = Bodies.bind(c, Request.class, "Invalid request body");
        if (r == null) {
            return null;
        }
        String name = GoStrings.trimSpace(r.name);
        String problem = NotificationChannelController.nameProblem(name);
        if (problem == null && !TYPES.contains(r.ruleType)) {
            problem = "Invalid rule type.";
        }
        if (problem == null && !SEVERITIES.contains(r.severity)) {
            problem = "Severity must be critical, warning, info, or empty for auto.";
        }
        if (problem != null) {
            c.json(422, GoJson.error(problem));
            return null;
        }
        return new Request(r.channelId, name, r.ruleType, r.config,
                r.cooldownMinutes <= 0 ? DEFAULT_COOLDOWN_MINUTES : r.cooldownMinutes, r.severity);
    }

    private boolean rejected(Ctx c, Request r) {
        Handle tx = Db.tx(c);
        String problem = notificationChannelController.find(tx, r.channelId, AuthContext.projectId(c)) == null
                ? "Channel not found in this project."
                : ruleConfigs.problem(tx, AuthContext.projectId(c), r.ruleType, r.config);
        if (problem != null) {
            c.json(422, GoJson.error(problem));
        }
        return problem != null;
    }

    /** Resolves the pages a rule's open alerts hold, and forgets the alerts: the rule is edited, disabled or deleted. */
    private void resolvePages(Handle tx, NotificationRule rule) {
        long sloId = RuleConfigs.sloTarget(rule.ruleType(), rule.config());
        if (sloId != 0) {
            pager.resolveRulePage(tx, rule.id(), SloAlertSource.dedupToken(sloId));
            notificationRuleStateRepository.delete(tx, rule.id());
            return;
        }
        for (NotificationRuleFiring firing : notificationRuleFiringRepository.findByRule(tx, rule.id())) {
            pager.resolveRulePage(tx, rule.id(), firing.token());
        }
        notificationRuleFiringRepository.deleteByRule(tx, rule.id());
    }
}
