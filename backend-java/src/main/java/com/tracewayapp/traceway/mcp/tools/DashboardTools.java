package com.tracewayapp.traceway.mcp.tools;

import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.mcp.api.ApiException;
import com.tracewayapp.traceway.mcp.json.Description;
import com.tracewayapp.traceway.mcp.json.Embedded;
import com.tracewayapp.traceway.mcp.json.GoStruct;
import com.tracewayapp.traceway.mcp.json.Required;
import com.tracewayapp.traceway.mcp.json.ToolInput;

import com.tracewayapp.traceway.util.GoStrings;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Dashboards as documents, and links to them. */
final class DashboardTools {
    private static final String PATH = "/api/dashboards";

    static final List<Tool> READ = List.of(
            Tool.passThrough("list_dashboards", Effect.READ, "List dashboards applied to the selected project.",
                    ProjectIn.class, (call, in) -> call.rawGet(in.path(PATH))),
            Tool.passThrough("dashboard_library", Effect.READ, """
                    List dashboards across accessible organizations with appliedProjectIds. Inspect shared scope \
                    before upsert.""",
                    ProjectTools.NoInput.class, (call, in) -> call.rawGet(PATH + "/library")),
            Tool.passThrough("export_dashboard", Effect.READ, "Export a dashboard as importable JSON. Preserve widget IDs and unrelated widgets when editing.",
                    DashboardId.class, DashboardTools::export));

    static final List<Tool> WRITE = List.of(
            Tool.passThrough("create_dashboard_embed", Effect.ADDITIVE, """
                    Issue an expiring read-only link to a dashboard applied to the selected project. Anyone \
                    holding the link views the dashboard without a Traceway account, directly or in an iframe, \
                    limited to the signed time range and tag_filters. The result carries the signed token (also \
                    inside url and embedPath): treat it as a credential and hand it only to the user who asked. \
                    It expires after five minutes unless an expiry is given (90 days at most) and cannot be \
                    revoked on its own; removing the dashboard from the project stops every link for that \
                    project. Only issue when requested by the user. To embed dashboards in the user's own \
                    application, their backend calls the same API per authorized viewer: read \
                    traceway://knowledge/dashboard-embedding.""",
                    Embed.class, DashboardTools::embed),
            Tool.passThrough("import_dashboards", Effect.DESTRUCTIVE, """
                    Create dashboards from a single JSON document or bundle and apply to the selected project. \
                    mode create (default) creates copies, even on retries; mode upsert matches names \
                    case-insensitively within the organization and replaces entire definitions/descriptions in \
                    ALL assigned projects, without concurrent-edit protection. Inspect dashboard_library and \
                    export_dashboard first. Only write when requested by the user. Read \
                    traceway://knowledge/dashboard-building.""",
                    Import.class, DashboardTools::importAll));

    private static final Pattern TIMEFRAME = Pattern.compile("(last)?[1-9][0-9]*[mhd]");
    /** A link cannot be revoked on its own, so the server bounds how long it lives. */
    private static final int EMBED_MAX_DAYS = 90;
    private static final int EMBED_MAX_TAG_FILTERS = 20;

    private DashboardTools() {}

    @ToolInput
    @GoStruct("mcpserver.dashboardIDIn")
    record DashboardId(
            @Embedded ProjectIn project,
            @Description("Dashboard numeric ID from list_dashboards or dashboard_library.") @Required long id) {}

    private static Map<String, Object> export(ToolCall call, DashboardId in) throws ToolException, ApiException {
        String project = in.project.id();
        ToolCall.positive("id", in.id);
        return call.rawGet(ToolCall.in(project, PATH + "/" + in.id + "/export"));
    }

    @ToolInput
    @GoStruct("mcpserver.dashboardEmbedIn")
    record Embed(
            @Embedded ProjectIn project,
            @Description("Dashboard numeric ID from list_dashboards. The dashboard must be applied to the project.")
            @Required long id,
            @Description("""
                    Relative window: a positive whole number followed by m, h or d, such as 30m, 42h or 7d, up \
                    to 731 days. Default the last 42 hours. With an expiry it is resolved each time the link is \
                    opened; without one, at issuance. Excludes from and to.""")
            String timeframe,
            @Description("Start of a fixed range, RFC 3339. Requires to.") String from,
            @Description("End of a fixed range, RFC 3339. Requires from.") String to,
            @Description("""
                    Tag values every widget is limited to, such as {"account_id":"acme"}. They win over a filter \
                    saved on a widget for the same tag. At most 20, no empty tag or value.""")
            Map<String, String> tagFilters,
            @Description("Lifetime in whole days, 1 to 90. Default five minutes. Excludes expires_at.")
            long expiresInDays,
            @Description("Expiry as an RFC 3339 timestamp, at most 90 days ahead.") String expiresAt,
            @Description("light or dark (default dark).") String theme) {}

    private static Map<String, Object> embed(ToolCall call, Embed in) throws ToolException, ApiException {
        String project = in.project.id();
        ToolCall.positive("id", in.id);
        OffsetDateTime from = moment("from", in.from);
        OffsetDateTime to = moment("to", in.to);
        OffsetDateTime expiresAt = moment("expires_at", in.expiresAt);
        String problem = embedProblem(in, from, to, expiresAt);
        if (problem != null) {
            throw ToolException.usage(problem);
        }
        StringBuilder path = new StringBuilder(ToolCall.in(project, PATH + "/" + in.id + "/embed-token"));
        if (!in.timeframe.isEmpty()) {
            path.append("&timeframe=").append(ToolCall.escape(in.timeframe));
        }
        if (!in.theme.isEmpty()) {
            path.append("&theme=").append(in.theme);
        }
        Fields body = new Fields().setUnlessEmpty("from", from).setUnlessEmpty("to", to)
                .setUnlessEmpty("tagFilters", in.tagFilters)
                .setUnlessEmpty("expiresInDays", in.expiresInDays)
                .setUnlessEmpty("expiresAt", expiresAt == null ? null : expiresAt.truncatedTo(ChronoUnit.SECONDS));
        Map<String, Object> link = call.rawPost(path.toString(), body);
        if (link.get("embedPath") instanceof String embedPath) {
            link.put("url", GoStrings.trimRight(call.instanceUrl(), "/") + embedPath);
        }
        return link;
    }

    private static OffsetDateTime moment(String parameter, String value) throws ToolException {
        try {
            return value.isEmpty() ? null : GoJson.parseTime(value).withOffsetSameInstant(ZoneOffset.UTC);
        } catch (IllegalArgumentException e) {
            throw ToolException.usage(parameter + " must be an RFC 3339 timestamp such as 2026-06-23T14:30:00Z");
        }
    }

    /** What the server would refuse, found before the write is sent. */
    private static String embedProblem(Embed in, OffsetDateTime from, OffsetDateTime to, OffsetDateTime expiresAt) {
        boolean fixed = from != null || to != null;
        if (!in.timeframe.isEmpty() && fixed) {
            return "use a relative timeframe or an explicit from and to range, not both";
        }
        if (!in.timeframe.isEmpty() && !TIMEFRAME.matcher(in.timeframe).matches()) {
            return "timeframe must be a positive whole number followed by m, h or d, such as 30m, 42h or 7d";
        }
        if ((from == null) != (to == null)) {
            return "a fixed range needs both from and to";
        }
        if (fixed && to.isBefore(from)) {
            return "to must not be before from";
        }
        if (in.expiresInDays != 0 && expiresAt != null) {
            return "use an expiry in days or an expiry timestamp, not both";
        }
        if (in.expiresInDays < 0 || in.expiresInDays > EMBED_MAX_DAYS) {
            return "the expiry must be between 1 and " + EMBED_MAX_DAYS + " days";
        }
        if (!List.of("", "light", "dark").contains(in.theme)) {
            return "theme must be light or dark";
        }
        Map<String, String> filters = in.tagFilters == null ? Map.of() : in.tagFilters;
        if (filters.size() > EMBED_MAX_TAG_FILTERS) {
            return "at most " + EMBED_MAX_TAG_FILTERS + " tag filters can be applied";
        }
        if (filters.entrySet().stream().anyMatch(f -> GoStrings.trimSpace(f.getKey()).isEmpty() || f.getValue().isEmpty())) {
            return "a tag filter needs a non-empty tag and value";
        }
        return filters.containsKey("__name__") ? "__name__ cannot be a tag filter" : null;
    }

    @ToolInput
    @GoStruct("mcpserver.importDashboardsIn")
    record Import(
            @Embedded ProjectIn project,
            @Description("""
                    Dashboard document with schemaVersion 1, name, optional description and widgets; or bundle \
                    with schemaVersion 1 and dashboards array. Widgets have id, title, widgetType and \
                    config.sources (type metric, name, aggregation, optional \
                    tagFilters/groupBy/label/complement; or type promql, logql or traceql with a numeric query \
                    and optional label/complement).""")
            @Required Map<String, Object> data,
            @Description("create (default) or upsert. Upsert replaces organization-wide matching names.")
            String mode) {}

    private static Map<String, Object> importAll(ToolCall call, Import in) throws ToolException, ApiException {
        String path = in.project.path(PATH + "/import");
        String mode = in.mode.isEmpty() ? "create" : in.mode;
        String problem = DashboardDocuments.problem(in.data, mode);
        if (problem != null) {
            throw ToolException.usage(problem);
        }
        return call.rawPost(path, GoJson.h("data", in.data, "mode", mode));
    }
}
