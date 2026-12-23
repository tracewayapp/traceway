package com.tracewayapp.traceway.mcp.tools;

import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.mcp.api.ApiException;
import com.tracewayapp.traceway.mcp.json.Description;
import com.tracewayapp.traceway.mcp.json.Embedded;
import com.tracewayapp.traceway.mcp.json.GoStruct;
import com.tracewayapp.traceway.mcp.json.Required;
import com.tracewayapp.traceway.mcp.json.ToolInput;

import java.util.List;
import java.util.Map;

/** Reading, pausing and snoozing alert rules; {@link AlertingTools} configures them. */
final class AlertRuleTools {
    private static final String PATH = "/api/notification-rules";

    static final List<Tool> READ = List.of(
            Tool.passThrough("list_notification_rules", Effect.READ, """
                    List the project's alert rules: id, name, ruleType (new_error, error_regression, \
                    error_rate_threshold, error_count_threshold, endpoint_p95_threshold, endpoint_p99_threshold, \
                    endpoint_error_rate, apdex_drop, throughput_drop, metric_threshold, no_data, \
                    task_duration_threshold, task_failure_rate, impact_score_*, ai_trace_cost, \
                    ai_conversation_cost, ai_flagged_content, check_down, slo_burn_rate, slo_budget_consumed), \
                    enabled, snoozedUntil, threshold config and the channels they notify.""",
                    ProjectIn.class, (call, in) -> call.rawGet(in.path(PATH))));

    static final List<Tool> WRITE = List.of(
            Tool.passThrough("set_notification_rule_enabled", Effect.IDEMPOTENT, """
                    Turn an alert rule on or off. Idempotent: it sets the requested state, so a rule already in \
                    it is left alone. MUTATING. A disabled rule notifies nobody until re-enabled, so say so to \
                    the user.""",
                    SetEnabled.class, AlertRuleTools::setEnabled),
            Tool.passThrough("snooze_notification_rule", Effect.ADDITIVE, """
                    Snooze an alert rule for duration_minutes from now (it is skipped entirely and comes back on \
                    its own); calling it again restarts the snooze, and 0 clears it. MUTATING. Prefer this over \
                    disabling for a known incident.""",
                    Snooze.class, AlertRuleTools::snooze));

    private AlertRuleTools() {}

    @ToolInput
    @GoStruct("mcpserver.ruleEnabledIn")
    record SetEnabled(
            @Embedded ProjectIn project,
            @Description("The rule's numeric id, from list_notification_rules.") @Required long id,
            @Description("true to turn the rule on, false to turn it off.") @Required boolean enabled) {}

    /**
     * Sets the state through the toggle route's {@code enabled} field, so repeating the call leaves the rule as asked.
     * A server older than that field flips the rule instead, which shows in its answer and is undone.
     */
    private static Map<String, Object> setEnabled(ToolCall call, SetEnabled in) throws ToolException, ApiException {
        String project = in.project.id();
        ToolCall.positive("id", in.id);
        String path = ToolCall.in(project, PATH + "/" + in.id + "/toggle");
        Map<String, Object> body = GoJson.h("enabled", in.enabled);
        Map<String, Object> rule = call.rawPost(path, body);
        if (!wentTheOtherWay(rule, in.enabled)) {
            return rule;
        }
        rule = call.rawPost(path, body);
        if (wentTheOtherWay(rule, in.enabled)) {
            throw ApiException.internal("alert rule " + in.id + " is still " + (in.enabled ? "disabled" : "enabled")
                    + " after a second toggle; it may have been changed at the same time, so check its state");
        }
        return rule;
    }

    private static boolean wentTheOtherWay(Map<String, Object> rule, boolean enabled) {
        return rule.get("enabled") instanceof Boolean state && state != enabled;
    }

    @ToolInput
    @GoStruct("mcpserver.ruleSnoozeIn")
    record Snooze(
            @Embedded ProjectIn project,
            @Description("The rule's numeric id, from list_notification_rules.") @Required long id,
            @Description("How long to snooze, in minutes. 0 clears the snooze.") @Required long durationMinutes) {}

    private static Map<String, Object> snooze(ToolCall call, Snooze in) throws ToolException, ApiException {
        String project = in.project.id();
        ToolCall.positive("id", in.id);
        if (in.durationMinutes < 0) {
            throw ToolException.usage("duration_minutes must be 0 or greater");
        }
        return call.rawPost(ToolCall.in(project, PATH + "/" + in.id + "/snooze"), GoJson.h("durationMinutes", in.durationMinutes));
    }
}
