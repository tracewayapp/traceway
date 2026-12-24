package com.tracewayapp.traceway.mcp.tools;

import com.tracewayapp.traceway.http.GoUrl;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.mcp.api.ApiClient;
import com.tracewayapp.traceway.mcp.api.ApiException;
import com.tracewayapp.traceway.util.GoQuote;
import com.tracewayapp.traceway.util.GoStrings;
import com.tracewayapp.traceway.util.Uuids;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * What a tool works with during one call.
 *
 * @param instanceUrl where the user's browser reaches this Traceway
 */
public record ToolCall(ApiClient api, String instanceUrl) {
    private static final Pattern TRACE_ID = Pattern.compile("[0-9a-fA-F]{32}");
    private static final Map<String, Object> NO_FIELDS = Map.of();

    Map<String, Object> rawGet(String path) throws ApiException {
        return api.raw("GET", path, null);
    }

    Map<String, Object> rawPost(String path, Object body) throws ApiException {
        return api.raw("POST", path, body);
    }

    /** A POST of an empty object. */
    Map<String, Object> rawPost(String path) throws ApiException {
        return rawPost(path, NO_FIELDS);
    }

    /** The path with the project it acts on; {@code path} is already escaped. */
    static String in(String project, String path) {
        return path + "?projectId=" + escape(project);
    }

    static String escape(String value) {
        return GoUrl.queryEscape(value);
    }

    /** A value as one segment of a path. */
    static String segment(String value) {
        return escape(value).replace("+", "%20");
    }

    static void positive(String parameter, long id) throws ToolException {
        if (id < 1) {
            throw ToolException.usage(parameter + " must be a positive integer");
        }
    }

    /** The value, or the default when it is empty. */
    static String oneOf(String parameter, String value, String defaultValue, List<String> allowed) throws ToolException {
        if (value.isEmpty()) {
            return defaultValue;
        }
        if (!allowed.contains(value)) {
            throw ToolException.usage(parameter + " must be one of: " + String.join(", ", allowed));
        }
        return value;
    }

    static void uuid(String parameter, String value) throws ToolException {
        if (Uuids.parse(value) == null) {
            throw ToolException.usage("invalid " + parameter + " " + GoQuote.quote(value) + ": must be a UUID");
        }
    }

    static void traceId(String parameter, String value) throws ToolException {
        if (!TRACE_ID.matcher(value.replace("-", "")).matches()) {
            throw ToolException.usage("invalid " + parameter + " " + GoQuote.quote(value)
                    + ": must be 32 hex characters or a UUID");
        }
    }

    /** The timestamp every lookup by id needs: without one the store would have to read every day it holds. */
    static OffsetDateTime timestamp(String parameter, String value) throws ToolException {
        String text = GoStrings.trimSpace(value);
        if (text.isEmpty()) {
            throw ToolException.usage(parameter + " is required: pass the record's timestamp (RFC3339, approximate within a day"
                    + " is fine). Recover it from the dashboard URL's ?t= param, an occurrence's recordedAt, or a"
                    + " notification's Occurred at");
        }
        try {
            return GoJson.parseTime(text);
        } catch (IllegalArgumentException e) {
            throw ToolException.usage(parameter + ": " + e.getMessage() + ". Pass RFC3339 like 2026-06-23T14:30:00Z");
        }
    }
}
