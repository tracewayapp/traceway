package com.tracewayapp.traceway.mcp.tools;

import com.tracewayapp.traceway.mcp.api.ApiException;

/**
 * Why a tool did not answer, as the model reads it: {@code error=<code>: <message>. Hint: <hint>}, with the codes of
 * the CLI's errors.
 */
public final class ToolException extends Exception {
    private ToolException(String text) {
        super(text, null, false, false);
    }

    /** An argument the tool refuses; the message names the parameter and lists the valid values. */
    static ToolException usage(String message) {
        return new ToolException("error=invalid_argument: " + message);
    }

    static ToolException noProject() {
        return new ToolException("error=no_project: no project selected. Hint: pass project_id (find ids with list_projects)"
                + " or set a default with 'traceway projects use <id>' on the host");
    }

    static ToolException of(ApiException e) {
        return new ToolException("error=" + e.code() + ": " + e.getMessage() + (e.hint().isEmpty() ? "" : ". Hint: " + e.hint()));
    }
}
