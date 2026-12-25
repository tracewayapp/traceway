package com.tracewayapp.traceway.services.notifications;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.notifications.NotificationRuleWithChannel;
import com.tracewayapp.traceway.models.notifications.ReportedAiTrace;
import com.tracewayapp.traceway.models.notifications.ReportedException;
import com.tracewayapp.traceway.models.notifications.RuleType;
import com.tracewayapp.traceway.models.telemetry.ExceptionOwner;
import com.tracewayapp.traceway.repositories.telemetry.AlertReads;
import com.tracewayapp.traceway.repositories.transactional.NotificationRuleRepository;
import com.tracewayapp.traceway.services.notifications.EventAlerts.Report;
import com.tracewayapp.traceway.services.telemetry.ExceptionOwners;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;

/**
 * Applies a stored batch to the project's event rules. Each rule remembers what it reported before it dispatches, so a
 * dispatch that keeps failing retries once per cooldown and not with every batch.
 */
@Service
class EventEvaluator {
    private final NotificationRuleRepository notificationRuleRepository;
    private final AlertReads alertReads;
    private final Cooldowns cooldowns;
    private final Dispatch dispatch;
    private final Db db;
    private final ProjectNames projectNames;
    private final ExceptionOwners exceptionOwners;
    private final Messages messages;

    EventEvaluator(NotificationRuleRepository notificationRuleRepository, AlertReads alertReads, Cooldowns cooldowns,
            Dispatch dispatch, Db db, ProjectNames projectNames, ExceptionOwners exceptionOwners, Messages messages) {
        this.notificationRuleRepository = notificationRuleRepository;
        this.alertReads = alertReads;
        this.cooldowns = cooldowns;
        this.dispatch = dispatch;
        this.db = db;
        this.projectNames = projectNames;
        this.exceptionOwners = exceptionOwners;
        this.messages = messages;
    }

    void evaluate(Report event) {
        try {
            Instant now = Instant.now();
            for (NotificationRuleWithChannel rule : db.transaction(
                    () -> notificationRuleRepository.findEnabledEventRules(event.projectId()))) {
                if (rule.snoozed(now)) {
                    continue;
                }
                switch (rule.ruleType()) {
                    case RuleType.NEW_ERROR -> newError(rule, event);
                    case RuleType.ERROR_REGRESSION -> errorRegression(rule, event);
                    case RuleType.AI_TRACE_COST -> aiTraceCost(rule, event);
                    case RuleType.AI_CONVERSATION_COST -> aiConversationCost(rule, event);
                    case RuleType.AI_FLAGGED_CONTENT -> aiFlaggedContent(rule, event);
                    default -> { }
                }
            }
        } catch (RuntimeException e) {
            Log.error("failed to evaluate event notification rules", e);
        }
    }

    private static Duration cooldown(NotificationRuleWithChannel rule) {
        return Minutes.of(rule.cooldownMinutes());
    }

    private static Map<String, Integer> occurrences(List<String> hashes) {
        Map<String, Integer> out = new LinkedHashMap<>();
        hashes.forEach(h -> out.merge(h, 1, Integer::sum));
        return out;
    }

    private static <T> T config(NotificationRuleWithChannel rule, Class<T> type) {
        try {
            return RawJson.decode(rule.config(), type);
        } catch (JacksonException e) {
            return null;
        }
    }

    private void newError(NotificationRuleWithChannel rule, Report event) {
        record Config(List<String> ignorePatterns) {}
        Config cfg = config(rule, Config.class);
        List<String> ignored = cfg == null || cfg.ignorePatterns == null ? List.of() : cfg.ignorePatterns;
        UUID projectId = event.projectId();
        occurrences(event.exceptionHashes()).forEach((hash, inBatch) -> {
            String key = Cooldowns.key(rule.id(), hash);
            if (cooldowns.isDuplicate(key, cooldown(rule))) {
                return;
            }
            try {
                // Seen before this batch: new again only when it was archived and has not come back since.
                if (alertReads.occurrences(projectId, hash) > inBatch && (!archived(projectId, hash)
                        || alertReads.occurrencesSinceArchive(projectId, hash) > inBatch)) {
                    return;
                }
            } catch (RuntimeException e) {
                Log.error("new_error check failed", e);
                return;
            }
            Messages.ExceptionDetails details = details(event, hash);
            if (ignored(details.errorType(), ignored)) {
                return;
            }
            cooldowns.record(key);
            dispatch.dispatch(rule, messages.newError(details, projectNames.of(rule.projectId())));
        });
    }

    private boolean archived(UUID projectId, String hash) {
        try {
            return alertReads.isArchived(projectId, hash);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void errorRegression(NotificationRuleWithChannel rule, Report event) {
        for (String hash : new LinkedHashSet<>(event.exceptionHashes())) {
            String key = Cooldowns.key(rule.id(), hash);
            if (cooldowns.isDuplicate(key, cooldown(rule))) {
                continue;
            }
            try {
                if (!alertReads.isArchived(event.projectId(), hash)) {
                    continue;
                }
            } catch (RuntimeException e) {
                Log.error("error_regression check failed", e);
                continue;
            }
            Messages.ExceptionDetails details = details(event, hash);
            cooldowns.record(key);
            dispatch.dispatch(rule, messages.errorRegression(details, projectNames.of(rule.projectId())));
        }
    }

    /** Case-insensitive substrings; {@code *} is dropped from a pattern. */
    static boolean ignored(String errorType, List<String> patterns) {
        String type = errorType.toLowerCase(Locale.ROOT);
        for (String raw : patterns) {
            String pattern = raw == null ? "" : raw.strip().toLowerCase(Locale.ROOT);
            if (!pattern.isEmpty() && type.contains(pattern.replace("*", ""))) {
                return true;
            }
        }
        return false;
    }

    /** The newest occurrence in the batch; storage is read only when the batch does not carry the rows. */
    private Messages.ExceptionDetails details(Report event, String hash) {
        ReportedException latest = null;
        for (ReportedException e : event.exceptions()) {
            if (e.exceptionHash().equals(hash) && (latest == null || e.recordedAt().isAfter(latest.recordedAt()))) {
                latest = e;
            }
        }
        if (latest == null) {
            try {
                latest = alertReads.latestException(event.projectId(), hash).orElse(null);
            } catch (RuntimeException e) {
                Log.error("failed to load exception " + hash + " for a notification", e);
            }
        }
        if (latest == null) {
            return Messages.ExceptionDetails.unknown(hash);
        }
        AlertReads.Owner owner = AlertReads.Owner.NONE;
        try {
            owner = owner(latest);
        } catch (RuntimeException e) {
            Log.error("failed to resolve the entity of exception " + latest.id() + " for a notification", e);
        }
        return new Messages.ExceptionDetails(latest.id().toString(), hash, errorType(latest.stackTrace()), latest.stackTrace(),
                latest.attributes() == null ? Map.of() : latest.attributes(), latest.appVersion(), latest.serverName(),
                latest.recordedAt(), owner.traceType(), owner.name());
    }

    private AlertReads.Owner owner(ReportedException exception) {
        if (exception.traceId() == null || exception.spanId() == null) {
            return AlertReads.Owner.NONE;
        }
        ExceptionOwner owner = exceptionOwners.find(exception.projectId(), exception.traceId(), exception.spanId(),
                exception.recordedAt());
        return owner == null ? AlertReads.Owner.NONE : new AlertReads.Owner(owner.traceType(), owner.name());
    }

    static String errorType(String stackTrace) {
        if (stackTrace == null || stackTrace.isEmpty()) {
            return "Unknown Error";
        }
        String line = stackTrace.lines().findFirst().orElse("").strip();
        int colon = line.indexOf(':');
        return colon > 0 ? line.substring(0, colon) : line;
    }

    private void aiTraceCost(NotificationRuleWithChannel rule, Report event) {
        record Config(String traceName, double thresholdCost) {}
        Config cfg = config(rule, Config.class);
        if (cfg == null || cfg.thresholdCost <= 0) {
            return;
        }
        String only = cfg.traceName == null || cfg.traceName.equals("*") ? "" : cfg.traceName;
        for (ReportedAiTrace t : event.aiTraces()) {
            if (t.totalCost() < cfg.thresholdCost || (!only.isEmpty() && !t.traceName().equals(only))) {
                continue;
            }
            String key = Cooldowns.key(rule.id(), "ai_cost:" + t.traceName());
            if (cooldowns.isDuplicate(key, cooldown(rule))) {
                continue;
            }
            cooldowns.record(key);
            dispatch.dispatch(rule, Messages.aiTraceCost(t.traceName(), t.totalCost(), cfg.thresholdCost,
                    projectNames.of(event.projectId())));
        }
    }

    private void aiConversationCost(NotificationRuleWithChannel rule, Report event) {
        record Config(double thresholdCost) {}
        Config cfg = config(rule, Config.class);
        if (cfg == null || cfg.thresholdCost <= 0) {
            return;
        }
        List<String> ids = event.aiTraces().stream().map(ReportedAiTrace::conversationId)
                .filter(id -> id != null && !id.isEmpty()).distinct()
                .filter(id -> !cooldowns.isDuplicate(Cooldowns.key(rule.id(), "ai_conv_cost:" + id), cooldown(rule))).toList();
        if (ids.isEmpty()) {
            return;
        }
        Map<String, Double> costs;
        try {
            costs = alertReads.conversationCosts(event.projectId(), ids, Instant.now().minus(Duration.ofHours(24)));
        } catch (RuntimeException e) {
            Log.error("failed to load conversation costs for notification", e);
            return;
        }
        for (String id : ids) {
            double cost = costs.getOrDefault(id, 0.0);
            if (cost >= cfg.thresholdCost) {
                cooldowns.record(Cooldowns.key(rule.id(), "ai_conv_cost:" + id));
                dispatch.dispatch(rule, Messages.aiConversationCost(id, cost, cfg.thresholdCost,
                        projectNames.of(event.projectId())));
            }
        }
    }

    private void aiFlaggedContent(NotificationRuleWithChannel rule, Report event) {
        record Config(List<String> terms) {}
        Config cfg = config(rule, Config.class);
        if (cfg == null) {
            return;
        }
        // Without terms the rule fires on any flagged call.
        Set<String> only = new HashSet<>();
        for (String term : cfg.terms == null ? List.<String>of() : cfg.terms) {
            if (term != null && !term.isBlank()) {
                only.add(term.strip().toLowerCase(Locale.ROOT));
            }
        }
        for (ReportedAiTrace t : event.aiTraces()) {
            List<String> terms = t.flaggedTerms() == null ? List.of() : t.flaggedTerms();
            List<String> matched = only.isEmpty() ? terms : terms.stream().filter(only::contains).toList();
            if (!t.flagged() || matched.isEmpty()) {
                continue;
            }
            String conversation = t.conversationId() == null ? "" : t.conversationId();
            String subject = conversation.isEmpty() ? t.traceName() : conversation;
            String key = Cooldowns.key(rule.id(), "ai_flagged:" + subject);
            if (cooldowns.isDuplicate(key, cooldown(rule))) {
                continue;
            }
            cooldowns.record(key);
            dispatch.dispatch(rule, Messages.aiFlaggedContent(conversation, t.userId(), matched,
                    projectNames.of(event.projectId())).withDedupToken(subject));
        }
    }
}
