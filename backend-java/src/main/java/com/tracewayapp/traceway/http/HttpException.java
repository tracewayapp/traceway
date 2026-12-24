package com.tracewayapp.traceway.http;

import com.tracewayapp.traceway.json.GoJson;

/**
 * Ends a request with an error the client is told about. A handler or anything it calls throws it, and the server answers
 * with its status and body, so a {@code Transactional} route rolls back. What is not the client's to know is any other
 * exception: it answers 500 and is reported.
 */
public final class HttpException extends RuntimeException {
    private final int status;
    private final transient Object body;

    /** Answers {@code {"error": message}}. */
    public HttpException(int status, String message) {
        this(status, message, GoJson.error(message));
    }

    /** @param body answered in place of {@code {"error": message}}; null for an empty answer */
    public HttpException(int status, String message, Object body) {
        super(message, null, false, false);
        this.status = status;
        this.body = body;
    }

    public static HttpException badRequest(String message) {
        return new HttpException(400, message);
    }

    public static HttpException forbidden(String message) {
        return new HttpException(403, message);
    }

    public static HttpException notFound(String message) {
        return new HttpException(404, message);
    }

    public static HttpException conflict(String message) {
        return new HttpException(409, message);
    }

    /** 422: well-formed, and refused for what it says. */
    public static HttpException invalid(String message) {
        return new HttpException(422, message);
    }

    /** Without a body, as for a missing or unknown credential. */
    public static HttpException empty(int status) {
        return new HttpException(status, "status " + status, null);
    }

    public int status() {
        return status;
    }

    void answer(Ctx c) {
        if (body == null) {
            c.abortWithStatus(status);
        } else {
            c.abortWithStatusJson(status, body);
        }
    }
}
