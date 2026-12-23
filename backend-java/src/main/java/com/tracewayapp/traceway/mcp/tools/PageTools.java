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

/** On-call pages. */
final class PageTools {
    static final List<Tool> READ = List.of(
            Tool.passThrough("list_pages", Effect.READ, """
                    List on-call pages (alerts that paged a person through an escalation policy). status: active \
                    (open or acknowledged, the default), open, acknowledged, resolved. A page carries its rule, \
                    subject, urgency, eventCount and, for issue pages, the exceptionHash it was opened for.""",
                    ListPages.class, PageTools::list),
            Tool.passThrough("get_page", Effect.READ, """
                    Get one on-call page by its numeric id plus its delivery log: who was notified, on which \
                    contact method, at which escalation level, and whether it was acknowledged by link.""",
                    PageId.class, (call, in) -> call.rawGet(in.path(""))));

    static final List<Tool> WRITE = List.of(
            Tool.passThrough("acknowledge_page", Effect.IDEMPOTENT, """
                    Acknowledge an open on-call page: it stops escalating to the next level. MUTATING and \
                    visible to the whole team. Only call when the user asked to acknowledge this page.""",
                    PageId.class, PageTools::acknowledge),
            Tool.passThrough("resolve_page", Effect.DESTRUCTIVE, """
                    Resolve an open or acknowledged on-call page. archive_issue also archives the issue the page \
                    was opened for. MUTATING and not undoable from the API. Only call when the user said the \
                    problem is handled.""",
                    ResolvePage.class, PageTools::resolve));

    private static final List<String> STATUSES = List.of("active", "open", "acknowledged", "resolved");

    private PageTools() {}

    @ToolInput
    @GoStruct("mcpserver.listPagesIn")
    record ListPages(
            @Embedded ProjectIn project,
            @Embedded PageIn paging,
            @Description("active (default), open, acknowledged, or resolved.") String status) {}

    private static Map<String, Object> list(ToolCall call, ListPages in) throws ToolException, ApiException {
        String path = in.project.path("/api/pages");
        PageIn.Page page = in.paging.resolve();
        String status = ToolCall.oneOf("status", in.status, "active", STATUSES);
        return call.rawPost(path, GoJson.h("status", status, "pagination", page));
    }

    @ToolInput
    @GoStruct("mcpserver.pageIdIn")
    record PageId(
            @Embedded ProjectIn project,
            @Description("The page's numeric id, from list_pages or a /pages/<id> URL.") @Required long id) {
        String path(String action) throws ToolException {
            String projectId = project.id();
            ToolCall.positive("id", id);
            return ToolCall.in(projectId, "/api/pages/" + id + action);
        }
    }

    private static Map<String, Object> acknowledge(ToolCall call, PageId in) throws ToolException, ApiException {
        call.api().send("POST", in.path("/acknowledge"), Map.of());
        return GoJson.h("status", "acknowledged", "id", in.id);
    }

    @ToolInput
    @GoStruct("mcpserver.resolvePageIn")
    record ResolvePage(
            @Embedded PageId page,
            @Description("Also archive the issue the page was opened for. Only when the user asked for it.")
            boolean archiveIssue) {}

    private static Map<String, Object> resolve(ToolCall call, ResolvePage in) throws ToolException, ApiException {
        call.api().send("POST", in.page.path("/resolve"), GoJson.h("archiveIssue", in.archiveIssue));
        return GoJson.h("status", "resolved", "id", in.page.id, "archivedIssue", in.archiveIssue);
    }
}
