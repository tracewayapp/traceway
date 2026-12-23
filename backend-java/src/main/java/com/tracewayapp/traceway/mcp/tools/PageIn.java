package com.tracewayapp.traceway.mcp.tools;

import com.tracewayapp.traceway.mcp.json.Description;
import com.tracewayapp.traceway.mcp.json.ToolInput;

/** Which page of a list to read. Pages are smaller than the CLI's: the answer lands in a model's context. */
@ToolInput
record PageIn(
        @Description("Page number, 1-indexed. Default 1.") long page,
        @Description("Records per page, 1 to 100. Default 20; keep it at 10 to 20 for triage.") long pageSize) {

    record Page(long page, long pageSize) {}

    Page resolve() throws ToolException {
        Page resolved = new Page(page == 0 ? 1 : page, pageSize == 0 ? 20 : pageSize);
        if (resolved.page < 1) {
            throw ToolException.usage("page must be 1 or greater");
        }
        if (resolved.pageSize < 1 || resolved.pageSize > 100) {
            throw ToolException.usage("page_size must be between 1 and 100");
        }
        return resolved;
    }
}
