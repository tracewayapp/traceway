package com.tracewayapp.traceway.error;

import com.tracewayapp.traceway.json.Json;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Ends a request with an error the client is told about. A handler or anything it calls throws it, and the server answers
 * with its status and body, so a {@code Transactional} route rolls back. What is not the client's to know is any other
 * exception: it answers 500 and is reported.
 */
public class ApiException extends RuntimeException {
    private final int status;
    private final transient Object body;
    private final Map<String, String> headers = new LinkedHashMap<>();

    /** Answers {@code {"error": message}}. */
    public ApiException(int status, String message) {
        this(status, message, Json.error(message));
    }

    /** @param body answered in place of {@code {"error": message}}; null for an empty answer */
    public ApiException(int status, String message, Object body) {
        super(message, null, false, false);
        this.status = status;
        this.body = body;
    }

    public static ApiException badRequest(String message) {
        return new ApiException(400, message);
    }

    public static ApiException forbidden(String message) {
        return new ApiException(403, message);
    }

    public static ApiException notFound(String message) {
        return new ApiException(404, message);
    }

    public static ApiException conflict(String message) {
        return new ApiException(409, message);
    }

    /** 422: well-formed, and refused for what it says. */
    public static ApiException invalid(String message) {
        return new ApiException(422, message);
    }

    /** Without a body, as for a missing or unknown credential. */
    public static ApiException empty(int status) {
        return new ApiException(status, "status " + status, null);
    }

    /** Adds a header to the answer. */
    public final ApiException with(String header, String value) {
        headers.put(header, value);
        return this;
    }

    public int status() {
        return status;
    }

    public Object body() {
        return body;
    }

    public Map<String, String> headers() {
        return headers;
    }
}
