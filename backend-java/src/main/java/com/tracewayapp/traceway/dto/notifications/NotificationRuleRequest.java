package com.tracewayapp.traceway.dto.notifications;

import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.notifications.RuleType;
import com.tracewayapp.traceway.util.Strings;
import com.tracewayapp.traceway.validation.MaxBytes;
import com.tracewayapp.traceway.validation.OneOf;
import jakarta.validation.constraints.NotEmpty;
import org.jspecify.annotations.Nullable;

/**
 * A rule to create, or what an existing one becomes. What {@code config} holds depends on the type.
 *
 * @param severity how bad an alert of this rule is, {@code ""} to let each alert say so itself
 */
public record NotificationRuleRequest(
        int channelId,
        @NotEmpty(message = "Name is required.")
        @MaxBytes(value = 200, message = "Name must be 200 characters or fewer.")
        String name,
        @OneOf(message = "Invalid rule type.", value = {
                RuleType.ERROR_RATE_THRESHOLD, RuleType.ENDPOINT_P95_THRESHOLD, RuleType.ENDPOINT_P99_THRESHOLD,
                RuleType.APDEX_DROP, RuleType.METRIC_THRESHOLD, RuleType.METRIC_RELEASE_REGRESSION, RuleType.NO_DATA,
                RuleType.ERROR_COUNT_THRESHOLD, RuleType.TASK_DURATION_THRESHOLD, RuleType.TASK_FAILURE_RATE,
                RuleType.THROUGHPUT_DROP, RuleType.ENDPOINT_ERROR_RATE, RuleType.NEW_ERROR, RuleType.ERROR_REGRESSION,
                RuleType.IMPACT_SCORE_CRITICAL, RuleType.IMPACT_SCORE_HIGH, RuleType.IMPACT_SCORE_MEDIUM,
                RuleType.AI_TRACE_COST, RuleType.AI_CONVERSATION_COST, RuleType.AI_FLAGGED_CONTENT, RuleType.CHECK_DOWN,
                RuleType.SLO_BURN_RATE, RuleType.SLO_BUDGET_CONSUMED})
        String ruleType,
        @Nullable RawJson config,
        long cooldownMinutes,
        @OneOf(value = {"", "critical", "warning", "info"},
                message = "Severity must be critical, warning, info, or empty for auto.")
        String severity) {
    private static final int DEFAULT_COOLDOWN_MINUTES = 15;

    public NotificationRuleRequest {
        name = Strings.trimSpace(name);
        cooldownMinutes = cooldownMinutes <= 0 ? DEFAULT_COOLDOWN_MINUTES : cooldownMinutes;
    }
}
