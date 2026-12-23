package com.tracewayapp.traceway.mcp.tools;

import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.mcp.api.ApiException;

/** Reads one record by its id and the time it was recorded, which bounds what the store has to look through. */
final class RecordLookup {
    private RecordLookup() {}

    static <T> T read(ToolCall call, ProjectIn project, String path, String id, String recordedAt, Class<T> type)
            throws ToolException, ApiException {
        String projectId = project.id();
        ToolCall.uuid("id", id);
        return call.api().post(ToolCall.in(projectId, path + ToolCall.segment(id)),
                GoJson.h("recordedAt", ToolCall.timestamp("recorded_at", recordedAt)), type);
    }
}
