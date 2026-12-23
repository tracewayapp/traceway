package com.tracewayapp.traceway.mcp.text;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * One CLI command and the MCP tool that does the same thing.
 *
 * @param path    the command words after the binary name
 * @param tool    the tool, or empty for a command with no MCP counterpart, which the translation leaves alone
 * @param args    the positional arguments in order; a trailing {@code ...} takes every remaining one as an array
 * @param flags   flags whose parameter is not the flag in snake_case
 * @param implied parameters the command itself stands for ({@code alerts enable} is {@code enabled: true})
 * @param offline a CLI-only check the server repeats on every write, so a block of tool calls leaves it out
 */
record CliCommand(List<String> path, String tool, List<String> args, Map<String, String> flags,
                  Map<String, String> implied, boolean offline) {

    private static final Map<String, String> CONFIGURATION_FLAGS = Map.of("organization", "organization_id", "file", "data");

    /** The dictionary, the same pairs as {@code tool-map.md}. */
    static final List<CliCommand> ALL = List.of(
            command("projects list", "list_projects"),
            command("exceptions list", "list_exceptions"),
            command("exceptions show", "get_exception", "hash"),
            command("exceptions occurrence", "get_exception_occurrence", "id"),
            command("logs query", "query_logs").renaming(Map.of("service", "service_name")),
            command("endpoints list", "list_endpoints"),
            command("endpoints requests", "list_endpoint_requests", "endpoint"),
            command("endpoints show", "get_endpoint_request", "id"),
            command("endpoints chart", "endpoints_chart"),
            command("endpoints slow", "get_slow_endpoint_config", "endpoint"),
            command("tasks show", "get_task", "id"),
            command("ai-traces show", "get_ai_trace", "id"),
            command("sessions list", "list_sessions"),
            command("sessions show", "get_session", "id"),
            command("traces show", "get_trace", "id"),
            command("metrics query", "query_metrics"),
            command("metrics discover", "discover_metrics"),
            command("pages list", "list_pages"),
            command("pages show", "get_page", "id"),
            command("alerts list", "list_notification_rules"),
            command("monitors list", "list_checks"),
            command("monitors show", "get_check", "id"),
            command("post-mortems list", "list_post_mortems").renaming(Map.of("tag", "tags")),
            command("post-mortems show", "get_post_mortem", "id"),
            command("opamp rules list", "list_sdk_config_rules"),
            untranslated("opamp preview"),
            command("dashboards list", "list_dashboards"),
            command("dashboards library", "dashboard_library"),
            command("dashboards export", "export_dashboard", "id"),
            offline("dashboards validate"),
            configure("slos list", "list_slos"),
            configure("slos show", "get_slo", "id"),
            configure("slos series", "get_slo_series", "id"),
            configure("slos preview", "preview_slo"),
            configure("channels list", "list_notification_channels"),
            configure("teams list", "list_teams"),
            configure("schedules list", "list_oncall_schedules"),
            configure("schedules show", "get_oncall_schedule", "id"),
            configure("schedules timeline", "get_oncall_timeline", "id"),
            configure("escalation-policies list", "list_escalation_policies"),
            configure("contact-methods list", "list_contact_methods"),
            configure("notification-chains show", "get_user_notification_rules"),
            configure("notification-history list", "list_notification_history"),
            configure("oncall now", "get_oncall_now"),
            configure("oncall current", "get_current_oncall"),
            configure("organization-members list", "list_organization_members"),
            configure("status-pages list", "list_status_pages"),
            command("exceptions archive", "archive_exceptions", "hashes..."),
            command("exceptions unarchive", "unarchive_exceptions", "hashes..."),
            command("pages ack", "acknowledge_page", "id"),
            command("pages resolve", "resolve_page", "id"),
            command("alerts enable", "set_notification_rule_enabled", "id").implying("enabled", "true"),
            command("alerts disable", "set_notification_rule_enabled", "id").implying("enabled", "false"),
            command("alerts snooze", "snooze_notification_rule", "id").renaming(Map.of("minutes", "duration_minutes")),
            command("monitors run", "run_check", "id"),
            command("post-mortems create", "create_post_mortem").renaming(Map.of("content-file", "content_md", "tag", "tags", "incident", "incident_id")),
            command("post-mortems update", "update_post_mortem", "id").renaming(Map.of("content-file", "content_md", "tag", "tags", "incident", "incident_id")),
            command("endpoints mark-slow", "set_slow_endpoint", "endpoint"),
            untranslated("opamp rules create"),
            untranslated("opamp rules update"),
            command("opamp rules delete", "delete_sdk_config_rule", "id"),
            command("opamp rules reorder", "reorder_sdk_config_rules", "ids..."),
            command("dashboards import", "import_dashboards").renaming(Map.of("file", "data")),
            command("dashboards embed", "create_dashboard_embed", "id").renaming(Map.of("tag", "tag_filters")),
            command("tokens create", "create_read_token"),
            command("tokens list", "list_personal_access_tokens"),
            configure("monitors create", "create_check"),
            configure("monitors update", "update_check", "id"),
            configure("monitors delete", "delete_check", "id"),
            configure("slos create", "create_slo"),
            configure("slos update", "update_slo", "id"),
            configure("slos delete", "delete_slo", "id"),
            configure("status-pages create", "create_status_page"),
            configure("status-pages update", "update_status_page", "id"),
            configure("status-pages delete", "delete_status_page", "id"),
            configure("channels create", "create_notification_channel"),
            configure("channels update", "update_notification_channel", "id"),
            configure("channels delete", "delete_notification_channel", "id"),
            configure("channels test", "test_notification_channel", "id"),
            configure("alerts create", "create_notification_rule"),
            configure("alerts update", "update_notification_rule", "id"),
            configure("alerts delete", "delete_notification_rule", "id"),
            configure("teams create", "create_team"),
            configure("teams update", "update_team", "id"),
            configure("teams delete", "delete_team", "id"),
            configure("teams set-members", "set_team_members", "id"),
            configure("teams set-projects", "set_team_projects", "id"),
            configure("schedules create", "create_oncall_schedule"),
            configure("schedules update", "update_oncall_schedule", "id"),
            configure("schedules delete", "delete_oncall_schedule", "id"),
            configure("schedules create-override", "create_oncall_override", "id"),
            configure("schedules delete-override", "delete_oncall_override", "id", "child_id"),
            configure("escalation-policies create", "create_escalation_policy"),
            configure("escalation-policies update", "update_escalation_policy", "id"),
            configure("escalation-policies delete", "delete_escalation_policy", "id"),
            configure("contact-methods create", "create_contact_method"),
            configure("contact-methods update", "update_contact_method", "id"),
            configure("contact-methods delete", "delete_contact_method", "id"),
            configure("contact-methods test", "test_contact_method", "id"),
            configure("contact-methods verify", "verify_contact_method", "id"),
            configure("contact-methods resend-code", "resend_contact_method_code", "id"),
            configure("notification-chains replace", "set_user_notification_rules"),
            untranslated("login"),
            untranslated("logout"),
            untranslated("version"),
            untranslated("mcp"),
            untranslated("profiles list"),
            untranslated("profiles use"),
            untranslated("projects use"),
            untranslated("setup apply"),
            offline("slos validate"),
            offline("channels validate"),
            offline("alerts validate"),
            offline("teams validate"),
            offline("schedules validate"),
            offline("escalation-policies validate"),
            offline("contact-methods validate"),
            offline("notification-chains validate"),
            offline("status-pages validate"));

    static final Set<String> NOUNS = ALL.stream().map(c -> c.path.getFirst()).collect(Collectors.toUnmodifiableSet());

    private static CliCommand command(String path, String tool, String... args) {
        return new CliCommand(List.of(path.split(" ")), tool, List.of(args), Map.of(), Map.of(), false);
    }

    private static CliCommand configure(String path, String tool, String... args) {
        return command(path, tool, args).renaming(CONFIGURATION_FLAGS);
    }

    private static CliCommand untranslated(String path) {
        return command(path, "");
    }

    private static CliCommand offline(String path) {
        return new CliCommand(List.of(path.split(" ")), "", List.of(), Map.of(), Map.of(), true);
    }

    private CliCommand renaming(Map<String, String> renamed) {
        return new CliCommand(path, tool, args, renamed, implied, offline);
    }

    private CliCommand implying(String param, String value) {
        return new CliCommand(path, tool, args, flags, Map.of(param, value), offline);
    }

    /** The command with the longest path the words start with, or null. */
    static CliCommand find(List<String> words) {
        CliCommand best = null;
        for (CliCommand command : ALL) {
            int length = command.path.size();
            if (length <= words.size() && (best == null || length > best.path.size())
                    && command.path.equals(words.subList(0, length))) {
                best = command;
            }
        }
        return best;
    }
}
