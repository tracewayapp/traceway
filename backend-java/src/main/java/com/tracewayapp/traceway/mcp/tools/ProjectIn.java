package com.tracewayapp.traceway.mcp.tools;

import com.tracewayapp.traceway.mcp.json.Description;
import com.tracewayapp.traceway.mcp.json.ToolInput;

/** The project a tool works on. */
@ToolInput
record ProjectIn(
        @Description("""
                Project to query. Optional when a default project is configured on the host (the CLI's projects use); \
                find ids with list_projects.""")
        String projectId) {

    /** The project's id. A server mounted over HTTP has no default to fall back to. */
    String id() throws ToolException {
        if (projectId.isEmpty()) {
            throw ToolException.noProject();
        }
        return projectId;
    }

    /** The path with the project it acts on. */
    String path(String path) throws ToolException {
        return ToolCall.in(id(), path);
    }
}
