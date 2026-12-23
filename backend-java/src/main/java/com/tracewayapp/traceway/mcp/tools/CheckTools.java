package com.tracewayapp.traceway.mcp.tools;

import com.tracewayapp.traceway.mcp.json.Description;
import com.tracewayapp.traceway.mcp.json.Embedded;
import com.tracewayapp.traceway.mcp.json.GoStruct;
import com.tracewayapp.traceway.mcp.json.Required;
import com.tracewayapp.traceway.mcp.json.ToolInput;

import java.util.List;

/** Monitors: reading and running them; {@link AlertingTools} configures them. */
final class CheckTools {
    private static final String PATH = "/api/synthetics/checks";

    static final List<Tool> READ = List.of(
            Tool.passThrough("list_checks", Effect.READ, """
                    List the project's monitors (synthetic checks): id, name, checkType (http, tcp, browser), \
                    config (URL or host and assertions), intervalSeconds, enabled, currentStatus (up, down or \
                    pending) and consecutiveFailures.""",
                    ProjectIn.class, (call, in) -> call.rawGet(in.path(PATH))),
            Tool.passThrough("get_check", Effect.READ, """
                    Get one monitor by numeric id with its recent incidents (when it went down, when it \
                    recovered, incident titles and linked post-mortems).""",
                    CheckId.class, (call, in) -> call.rawGet(in.path(""))));

    static final List<Tool> WRITE = List.of(
            Tool.passThrough("run_check", Effect.ADDITIVE, """
                    Queue an immediate run of a monitor, for example to confirm a fix. Fails with 422 when a run \
                    is already queued or browser checks are disabled. The result shows up in get_check after the \
                    run.""",
                    CheckId.class, (call, in) -> call.rawPost(in.path("/run"))));

    private CheckTools() {}

    @ToolInput
    @GoStruct("mcpserver.checkIdIn")
    record CheckId(
            @Embedded ProjectIn project,
            @Description("The monitor's numeric id, from list_checks or a /monitors/<id> URL.") @Required long id) {
        String path(String action) throws ToolException {
            String projectId = project.id();
            ToolCall.positive("id", id);
            return ToolCall.in(projectId, PATH + "/" + id + action);
        }
    }
}
