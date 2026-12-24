package com.tracewayapp.traceway.mcp.tools;

import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.mcp.api.ApiException;
import com.tracewayapp.traceway.mcp.json.Description;
import com.tracewayapp.traceway.mcp.json.Embedded;
import com.tracewayapp.traceway.mcp.json.GoStruct;
import com.tracewayapp.traceway.mcp.json.ToolInput;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/**
 * Configuring alerting: channels, rules, teams, schedules, policies, monitors, SLOs, status pages and the caller's own
 * delivery settings. Every tool sends one request of the API and takes the same arguments.
 */
final class AlertingTools {
    private static final String WRITE_NOTICE = """
             MUTATING: only on the user's request. project_id is required for organization opt-in and audit \
            attribution, including personal settings.""";

    /** Whose settings a request works on. */
    private enum Scope { PROJECT, ORGANIZATION, USER }

    /** @param body what the request carries, or null when it takes nothing */
    private record Operation(String tool, Effect effect, Scope scope, String method, String path, AlertingBody body,
            String description) {
        boolean writes() {
            return effect != Effect.READ;
        }

        Tool toTool() {
            return Tool.passThrough(tool, effect, writes() ? description + WRITE_NOTICE : description, Configuration.class,
                    (call, in) -> run(call, this, in));
        }
    }

    private static final List<Operation> OPERATIONS = List.of(
            new Operation("list_notification_channels", Effect.READ, Scope.PROJECT,
                    "GET", "/api/notification-channels", null,
                    """
                    List project notification channels and their configuration. Treat webhook URLs and adapter \
                    credentials as secrets."""),
            new Operation("create_notification_channel", Effect.ADDITIVE, Scope.PROJECT,
                    "POST", "/api/notification-channels", AlertingBody.CHANNEL,
                    """
                    Create a project notification channel. data: name, channelType (email, slack, webhook, \
                    github, pushover, telegram, escalation), config, optional enabled. An escalation config has \
                    policyId from the same organization."""),
            new Operation("update_notification_channel", Effect.DESTRUCTIVE, Scope.PROJECT,
                    "PUT", "/api/notification-channels/{id}", AlertingBody.CHANNEL,
                    """
                    Replace a project's channel name, channelType and config; optional enabled preserves its \
                    state when omitted. Read channels first and preserve settings. No concurrent-edit \
                    protection."""),
            new Operation("delete_notification_channel", Effect.DESTRUCTIVE, Scope.PROJECT,
                    "DELETE", "/api/notification-channels/{id}", null,
                    """
                    Delete a project notification channel. Attached alert rules are deleted with the channel; \
                    inspect them first."""),
            new Operation("test_notification_channel", Effect.ADDITIVE, Scope.PROJECT,
                    "POST", "/api/notification-channels/{id}/test", null,
                    """
                    Send a REAL test notification to this channel. An escalation channel opens a real on-call \
                    page and notifies responders; resolve the test page afterwards. Only when the user requests \
                    delivery testing."""),
            new Operation("create_notification_rule", Effect.ADDITIVE, Scope.PROJECT,
                    "POST", "/api/notification-rules", AlertingBody.RULE,
                    """
                    Create a project alert rule. data: name, channelId, ruleType, config; optional \
                    cooldownMinutes and severity (empty for auto, info, warning, critical). Read \
                    alert-configuration for exact rule-specific config fields."""),
            new Operation("update_notification_rule", Effect.DESTRUCTIVE, Scope.PROJECT,
                    "PUT", "/api/notification-rules/{id}", AlertingBody.RULE,
                    """
                    Replace a project's alert rule name, channelId, ruleType, config, cooldownMinutes and \
                    severity. Read list_notification_rules first and preserve settings. Omitted \
                    cooldown/severity use defaults; type/channel/condition changes reset evaluation state. No \
                    concurrent-edit protection."""),
            new Operation("delete_notification_rule", Effect.DESTRUCTIVE, Scope.PROJECT,
                    "DELETE", "/api/notification-rules/{id}", null,
                    "Delete a project alert rule permanently. Prefer snoozing or disabling for temporary suppression."),
            new Operation("list_teams", Effect.READ, Scope.ORGANIZATION,
                    "GET", "/api/organizations/{organizationId}/teams", null,
                    "List organization teams with members and assigned projects."),
            new Operation("create_team", Effect.ADDITIVE, Scope.ORGANIZATION,
                    "POST", "/api/organizations/{organizationId}/teams", AlertingBody.TEAM,
                    """
                    Create an organization team. data: name, optional description, memberUserIds and projectIds. \
                    Requires organization admin/owner."""),
            new Operation("update_team", Effect.DESTRUCTIVE, Scope.ORGANIZATION,
                    "PUT", "/api/organizations/{organizationId}/teams/{id}", AlertingBody.TEAM,
                    """
                    Update organization team name/description; optional memberUserIds/projectIds replace \
                    complete sets when present. Requires admin/owner; preserve unrelated fields."""),
            new Operation("delete_team", Effect.DESTRUCTIVE, Scope.ORGANIZATION,
                    "DELETE", "/api/organizations/{organizationId}/teams/{id}", null,
                    """
                    Delete an organization team and its schedules. Policy references block deletion; inspect \
                    dependencies first; requires admin/owner."""),
            new Operation("set_team_members", Effect.DESTRUCTIVE, Scope.ORGANIZATION,
                    "PUT", "/api/organizations/{organizationId}/teams/{id}/members", AlertingBody.TEAM_MEMBERS,
                    """
                    Replace the COMPLETE team membership with data.userIds (integer array, [] clears it). \
                    Requires organization admin/owner; inspect schedules using these members first."""),
            new Operation("set_team_projects", Effect.DESTRUCTIVE, Scope.ORGANIZATION,
                    "PUT", "/api/organizations/{organizationId}/teams/{id}/projects", AlertingBody.TEAM_PROJECTS,
                    """
                    Replace the COMPLETE set of team projects with data.projectIds (UUID array, [] clears it). \
                    Requires organization admin/owner."""),
            new Operation("list_oncall_schedules", Effect.READ, Scope.ORGANIZATION,
                    "GET", "/api/organizations/{organizationId}/schedules", null,
                    "List organization on-call schedules."),
            new Operation("create_oncall_schedule", Effect.ADDITIVE, Scope.ORGANIZATION,
                    "POST", "/api/organizations/{organizationId}/schedules", AlertingBody.SCHEDULE,
                    """
                    Create an on-call schedule. data: teamId, name, timezone (IANA), definition, optional \
                    description. Read oncall-configuration for layer/rotation schema; requires organization \
                    admin/owner."""),
            new Operation("update_oncall_schedule", Effect.DESTRUCTIVE, Scope.ORGANIZATION,
                    "PUT", "/api/organizations/{organizationId}/schedules/{id}", AlertingBody.SCHEDULE,
                    """
                    Replace schedule teamId, name, timezone, definition and description. Read \
                    get_oncall_schedule first, preserve layers, then verify timeline across handoffs/DST. \
                    Requires admin/owner; no concurrent-edit protection."""),
            new Operation("delete_oncall_schedule", Effect.DESTRUCTIVE, Scope.ORGANIZATION,
                    "DELETE", "/api/organizations/{organizationId}/schedules/{id}", null,
                    """
                    Delete an on-call schedule; inspect escalation policies referencing it first. Requires \
                    organization admin/owner."""),
            new Operation("get_oncall_schedule", Effect.READ, Scope.ORGANIZATION,
                    "GET", "/api/organizations/{organizationId}/schedules/{id}", null,
                    "Get an on-call schedule definition, layers and overrides before editing."),
            new Operation("get_oncall_timeline", Effect.READ, Scope.ORGANIZATION,
                    "GET", "/api/organizations/{organizationId}/schedules/{id}/timeline", null,
                    """
                    Preview a saved schedule's effective shifts and overrides. Supply RFC3339 from/to, at most \
                    62 days apart. Verify rotation handoffs and coverage after editing."""),
            new Operation("create_oncall_override", Effect.ADDITIVE, Scope.ORGANIZATION,
                    "POST", "/api/organizations/{organizationId}/schedules/{id}/overrides", AlertingBody.OVERRIDE,
                    """
                    Create temporary coverage for schedule id. data: userId, startAt and endAt (RFC3339). \
                    Organization members may create overrides; this changes who receives pages during that \
                    window."""),
            new Operation("delete_oncall_override", Effect.DESTRUCTIVE, Scope.ORGANIZATION,
                    "DELETE", "/api/organizations/{organizationId}/schedules/{id}/overrides/{childId}", null,
                    """
                    Delete override child_id from schedule id. Allowed to the creator, covered person or \
                    organization admin; underlying rotation resumes."""),
            new Operation("list_escalation_policies", Effect.READ, Scope.ORGANIZATION,
                    "GET", "/api/organizations/{organizationId}/escalation-policies", null,
                    "List organization escalation policies and their definitions."),
            new Operation("create_escalation_policy", Effect.ADDITIVE, Scope.ORGANIZATION,
                    "POST", "/api/organizations/{organizationId}/escalation-policies", AlertingBody.POLICY,
                    """
                    Create an escalation policy. data: name and definition containing ordered steps, targets, \
                    delays and repeat behavior. Read oncall-configuration first. Requires organization \
                    admin/owner."""),
            new Operation("update_escalation_policy", Effect.DESTRUCTIVE, Scope.ORGANIZATION,
                    "PUT", "/api/organizations/{organizationId}/escalation-policies/{id}", AlertingBody.POLICY,
                    """
                    Replace escalation policy name and full definition. Preserve unrelated steps and inspect \
                    referencing escalation channels. Open pages retain their policy snapshots. Requires \
                    admin/owner; no concurrent-edit protection."""),
            new Operation("delete_escalation_policy", Effect.DESTRUCTIVE, Scope.ORGANIZATION,
                    "DELETE", "/api/organizations/{organizationId}/escalation-policies/{id}", null,
                    """
                    Delete an escalation policy. Inspect referencing channels and open pages first; server \
                    enforces dependency restrictions. Requires organization admin/owner."""),
            new Operation("list_contact_methods", Effect.READ, Scope.USER,
                    "GET", "/api/contact-methods", null,
                    """
                    List only the authenticated person's contact methods and verification/enabled states. \
                    Adapter configuration can contain secrets."""),
            new Operation("create_contact_method", Effect.ADDITIVE, Scope.USER,
                    "POST", "/api/contact-methods", AlertingBody.CONTACT_METHOD,
                    """
                    Create your own contact method. data: methodType (email, slack, pushover, telegram, sms), \
                    config, optional enabled. SMS creation sends a real verification code and requires \
                    configured SMS service."""),
            new Operation("update_contact_method", Effect.DESTRUCTIVE, Scope.USER,
                    "PUT", "/api/contact-methods/{id}", AlertingBody.CONTACT_METHOD_CHANGES,
                    """
                    Update your own contact method using data.methodType, config and/or enabled. Omitted fields \
                    are preserved. Changing SMS destination requires verification again and may send a code."""),
            new Operation("delete_contact_method", Effect.DESTRUCTIVE, Scope.USER,
                    "DELETE", "/api/contact-methods/{id}", null,
                    """
                    Delete your own contact method; inspect personal notification chains before removing a \
                    delivery destination."""),
            new Operation("test_contact_method", Effect.ADDITIVE, Scope.USER,
                    "POST", "/api/contact-methods/{id}/test", null,
                    """
                    Send a REAL test notification to your own saved contact method. Only on explicit \
                    delivery-test request."""),
            new Operation("verify_contact_method", Effect.DESTRUCTIVE, Scope.USER,
                    "POST", "/api/contact-methods/{id}/verify", AlertingBody.VERIFICATION,
                    """
                    Verify your own SMS contact method using data.code, the six-digit code provided by its \
                    owner. Do not guess codes; attempts are limited."""),
            new Operation("resend_contact_method_code", Effect.ADDITIVE, Scope.USER,
                    "POST", "/api/contact-methods/{id}/resend-code", null,
                    """
                    Send a new REAL SMS verification code to your own contact method. Rate limited; only when \
                    requested."""),
            new Operation("list_status_pages", Effect.READ, Scope.ORGANIZATION,
                    "GET", "/api/organizations/{organizationId}/status-pages", null,
                    """
                    List the organization's status pages with their monitor IDs (checkIds), slug, visibility and \
                    custom domain. Each page includes updatedAt, the revision required for updates."""),
            new Operation("create_status_page", Effect.ADDITIVE, Scope.ORGANIZATION,
                    "POST", "/api/organizations/{organizationId}/status-pages", AlertingBody.STATUS_PAGE,
                    """
                    Create an organization status page. data: name, slug (3-60 lowercase letters, digits or \
                    hyphens, no leading or trailing hyphen, unique), checkIds (1-50 monitor IDs of this \
                    organization), optional isPublic, description, customDomain. Omitted isPublic saves a \
                    PRIVATE page (404 to visitors); isPublic true publishes the page for anyone to read. \
                    Requires organization admin/owner."""),
            new Operation("update_status_page", Effect.DESTRUCTIVE, Scope.ORGANIZATION,
                    "PUT", "/api/organizations/{organizationId}/status-pages/{id}", AlertingBody.STATUS_PAGE_UPDATE,
                    """
                    Replace a status page's name, slug, isPublic, checkIds, description and customDomain. Read \
                    list_status_pages first. Set data.expectedUpdatedAt to that page’s updatedAt and resend \
                    every field. Omitting isPublic makes it private. On 409, re-read and review changes before \
                    retrying. Changing slug or customDomain changes the page's public address. Requires \
                    organization admin/owner."""),
            new Operation("delete_status_page", Effect.DESTRUCTIVE, Scope.ORGANIZATION,
                    "DELETE", "/api/organizations/{organizationId}/status-pages/{id}", null,
                    """
                    Delete an organization status page permanently. Before deleting, confirm the page and \
                    explain that its manual incidents and their timeline updates are permanently deleted. \
                    Monitor incidents survive. Requires organization admin/owner."""),
            new Operation("list_organization_members", Effect.READ, Scope.ORGANIZATION,
                    "GET", "/api/organizations/{organizationId}/members", null,
                    """
                    List organization members and their user IDs for team membership, rotations and policy \
                    targets. Requires organization admin/owner."""),
            new Operation("get_user_notification_rules", Effect.READ, Scope.USER,
                    "GET", "/api/user-notification-rules", null,
                    """
                    Get your own ordered high/low urgency notification chains; each step references a \
                    contactMethodId and delayMinutes."""),
            new Operation("set_user_notification_rules", Effect.DESTRUCTIVE, Scope.USER,
                    "PUT", "/api/user-notification-rules", AlertingBody.CHAINS,
                    """
                    Replace BOTH personal high and low notification chains atomically. data: high and low arrays \
                    of {contactMethodId,delayMinutes}. Max 10 steps each, delays 0..120. Preserve the other \
                    chain; [] clears it and fallback delivery applies. Own enabled, verified methods only."""),
            new Operation("list_notification_history", Effect.READ, Scope.PROJECT,
                    "POST", "/api/notification-history", AlertingBody.HISTORY,
                    """
                    Read project notification delivery history. data: pagination {page,pageSize}, optional \
                    search, fromDate/toDate (RFC3339). This POST is read-only."""),
            new Operation("get_oncall_now", Effect.READ, Scope.ORGANIZATION,
                    "GET", "/api/organizations/{organizationId}/oncall/now", null,
                    "Read who is currently on call across an organization."),
            new Operation("get_current_oncall", Effect.READ, Scope.PROJECT,
                    "GET", "/api/oncall/current", null,
                    "Read the current on-call coverage for the selected project."),
            new Operation("create_check", Effect.ADDITIVE, Scope.PROJECT,
                    "POST", "/api/synthetics/checks", AlertingBody.MONITOR,
                    """
                    Create a project uptime monitor. data requires name, checkType (http or tcp), \
                    intervalSeconds, timeoutSeconds, failureThreshold and config. Optional enabled defaults to \
                    true. Read monitor-configuration for type-specific settings."""),
            new Operation("update_check", Effect.DESTRUCTIVE, Scope.PROJECT,
                    "PUT", "/api/synthetics/checks/{id}", AlertingBody.MONITOR_UPDATE,
                    """
                    Replace a monitor's name, intervalSeconds, timeoutSeconds, failureThreshold. Omit config to \
                    keep the stored probe settings, or supply a complete replacement config for HTTP or TCP. For \
                    an existing browser monitor always omit config. Playwright probes must be written, manually \
                    tested, reviewed and saved by hand in the dashboard. Read get_check first. The type is \
                    immutable. Optional enabled pauses or resumes the monitor and is preserved when omitted."""),
            new Operation("delete_check", Effect.DESTRUCTIVE, Scope.PROJECT,
                    "DELETE", "/api/synthetics/checks/{id}", null,
                    """
                    Delete a project monitor. It disappears from status pages, its queued and claimed run \
                    records and incidents are deleted, and its open check-down pages are resolved. Confirm \
                    affected status pages first."""),
            new Operation("list_slos", Effect.READ, Scope.PROJECT,
                    "GET", "/api/slos", null,
                    """
                    List the project's SLOs with definition (sliKind, sliConfig, targetPercent, windowDays), \
                    status, current SLI, remaining error budget and burn rate."""),
            new Operation("get_slo", Effect.READ, Scope.PROJECT,
                    "GET", "/api/slos/{id}", null,
                    "Get one SLO and the alert rules that reference it. Read it before update_slo."),
            new Operation("get_slo_series", Effect.READ, Scope.PROJECT,
                    "POST", "/api/slos/{id}/series", AlertingBody.SLO_SERIES,
                    """
                    Read an SLO's good/total buckets over time. data: fromDate and toDate (RFC3339, at most 91 \
                    days), optional intervalMinutes. This POST is read-only."""),
            new Operation("preview_slo", Effect.READ, Scope.PROJECT,
                    "POST", "/api/slos/preview", AlertingBody.SLO_PREVIEW,
                    """
                    Compute what an SLO definition would measure over the last 24 hours from raw telemetry, \
                    without saving. data: sliKind, sliConfig, bucketMinutes for metric. Returns good, total and \
                    sli (percent, null without data). This POST is read-only."""),
            new Operation("create_slo", Effect.ADDITIVE, Scope.PROJECT,
                    "POST", "/api/slos", AlertingBody.SLO,
                    """
                    Create a project SLO. data: name, sliKind (endpoint, span, task, monitor, metric, session), \
                    sliConfig, targetPercent (above 0, below 100), windowDays (7, 30, 90); bucketMinutes (1, 5, \
                    15, 60) for metric; optional description, enabled. Browser and mobile projects use session \
                    or a metric with aggregation distribution. Read slo-configuration for sliConfig fields and \
                    run preview_slo first."""),
            new Operation("update_slo", Effect.DESTRUCTIVE, Scope.PROJECT,
                    "PUT", "/api/slos/{id}", AlertingBody.SLO,
                    """
                    Replace an SLO's name, description, sliKind, sliConfig, targetPercent, windowDays and \
                    bucketMinutes; optional enabled is preserved when omitted. Read get_slo first and resend \
                    unchanged fields. Changing sliKind, sliConfig or bucketMinutes resets history and error \
                    budget; target and window changes keep it. No concurrent-edit protection."""),
            new Operation("delete_slo", Effect.DESTRUCTIVE, Scope.PROJECT,
                    "DELETE", "/api/slos/{id}", null,
                    """
                    Delete an SLO permanently with its history. Alert rules that reference it are deleted too \
                    and their open pages resolved; inspect get_slo first. Set enabled false with update_slo to \
                    pause instead."""));

    static final List<Tool> READ = OPERATIONS.stream().filter(o -> !o.writes()).map(Operation::toTool).toList();
    static final List<Tool> WRITE = OPERATIONS.stream().filter(Operation::writes).map(Operation::toTool).toList();

    private static final Duration LONGEST_TIMELINE = Duration.ofDays(62);

    private AlertingTools() {}

    @ToolInput
    @GoStruct("mcpserver.alertingConfigIn")
    record Configuration(
            @Embedded ProjectIn project,
            @Description("""
                    Organization ID for organization-scoped tools. For writes it must own project_id; org \
                    settings affect all its projects.""")
            long organizationId,
            @Description("Entity ID from its list/show tool; schedule ID for override operations.") long id,
            @Description("Override ID when deleting a schedule override.") long childId,
            @Description("""
                    JSON request object in the API's camelCase format, as described by this tool and its \
                    knowledge guide. Full replacement tools must preserve unrelated settings. Never paste \
                    secrets into chat; use an approved credential channel.""")
            Map<String, Object> data,
            @Description("Timeline start, RFC3339.") String from,
            @Description("Timeline end, RFC3339, at most 62 days after from.") String to) {}

    private static Map<String, Object> run(ToolCall call, Operation operation, Configuration in)
            throws ToolException, ApiException {
        boolean needsProject = operation.writes() || operation.scope == Scope.PROJECT;
        String project = needsProject ? in.project.id() : in.project.projectId();
        String problem = problem(operation, in);
        if (problem != null) {
            throw ToolException.usage(problem);
        }
        String path = ToolCall.in(project, operation.path
                .replace("{organizationId}", Long.toString(in.organizationId))
                .replace("{id}", Long.toString(in.id))
                .replace("{childId}", Long.toString(in.childId)));
        if (operation.path.endsWith("/timeline")) {
            path += "&from=" + ToolCall.escape(in.from) + "&to=" + ToolCall.escape(in.to);
        }
        Object body = operation.body == null && operation.method.equals("POST") ? Map.of() : in.data;
        return call.api().raw(operation.method, path, body);
    }

    private static String problem(Operation operation, Configuration in) {
        if (operation.scope == Scope.ORGANIZATION && in.organizationId < 1) {
            return "organizationId must be a positive integer";
        }
        if (operation.path.contains("{id}") && in.id < 1) {
            return "id must be a positive integer";
        }
        if (operation.path.contains("{childId}") && in.childId < 1) {
            return "childId must be a positive integer";
        }
        if (operation.path.endsWith("/timeline") && !drawable(in.from, in.to)) {
            return "timeline requires RFC3339 from/to, ordered and at most 62 days apart";
        }
        if (operation.body != null) {
            return operation.body.problem(in.data);
        }
        return in.data == null ? null : "this operation does not accept a body";
    }

    private static boolean drawable(String from, String to) {
        try {
            OffsetDateTime start = GoJson.parseTime(from);
            OffsetDateTime end = GoJson.parseTime(to);
            return start.isBefore(end) && Duration.between(start, end).compareTo(LONGEST_TIMELINE) <= 0;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
