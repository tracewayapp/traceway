package com.tracewayapp.traceway.middleware;

import com.fasterxml.jackson.databind.JsonNode;
import com.tracewayapp.traceway.http.Handler;
import com.tracewayapp.traceway.http.StatusText;
import com.tracewayapp.traceway.json.GoJson;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * {@code api_errors.middleware.go} and {@code basic_auth_token.middleware.go}: the Prometheus and Loki API groups
 * answer every error in their protocol's shape and accept a token as a Basic password.
 */
public final class ApiErrors {
    private ApiErrors() {}

    /** {@code BasicAuthToken}: {@code Authorization: Basic user:token} becomes {@code Bearer token}. */
    public static final Handler BASIC_AUTH_TOKEN = c -> {
        String auth = c.header("Authorization");
        if (auth.length() >= 6 && auth.substring(0, 6).equalsIgnoreCase("Basic ")) {
            try {
                String decoded = new String(Base64.getDecoder().decode(auth.substring(6)), StandardCharsets.UTF_8);
                int colon = decoded.indexOf(':');
                if (colon >= 0) {
                    String password = decoded.substring(colon + 1);
                    if (!password.isEmpty()) {
                        c.setRequestHeader("Authorization", "Bearer " + password);
                    }
                }
            } catch (IllegalArgumentException ignored) {
                // not Basic credentials
            }
        }
        c.next();
    };

    /** {@code PrometheusErrors}: {"status":"error","errorType":...,"error":...}. */
    public static final Handler PROMETHEUS_ERRORS = c -> {
        c.next();
        int status = c.responseStatus();
        if (status < 400 || c.streamingStarted()) {
            return;
        }
        byte[] body = c.bufferedBody();
        String message = "";
        try {
            JsonNode n = body.length == 0 ? null : GoJson.MAPPER.readTree(body);
            if (n != null && n.isObject()) {
                if ("error".equals(n.path("status").asText(null))) {
                    return;
                }
                if (n.path("error").isTextual()) {
                    message = n.get("error").asText();
                }
            }
        } catch (Exception ignored) {
            // not JSON
        }
        if (message.isEmpty()) {
            message = StatusText.of(status);
        }
        c.responseHeaders().set("Content-Type", "application/json; charset=utf-8");
        c.replaceResponseBody(GoJson.encode(GoJson.h("status", "error", "errorType", prometheusErrorType(status), "error", message)));
    };

    /** {@code LokiErrors}: the error message as plain text. */
    public static final Handler LOKI_ERRORS = c -> {
        c.next();
        int status = c.responseStatus();
        if (status < 400 || c.streamingStarted()) {
            return;
        }
        byte[] body = c.bufferedBody();
        String message = "";
        boolean json = false;
        try {
            JsonNode n = body.length == 0 ? null : GoJson.MAPPER.readTree(body);
            json = n != null;
            if (n != null && n.isObject() && n.path("error").isTextual()) {
                message = n.get("error").asText();
            }
        } catch (Exception ignored) {
            // not JSON
        }
        if (!json && !new String(body, StandardCharsets.UTF_8).isBlank()) {
            return;
        }
        if (message.isEmpty()) {
            message = StatusText.of(status);
        }
        c.responseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        c.replaceResponseBody(message.getBytes(StandardCharsets.UTF_8));
    };

    static String prometheusErrorType(int status) {
        if (status == 404) return "not_found";
        if (status == 401) return "unauthorized";
        if (status == 403) return "forbidden";
        if (status == 503) return "unavailable";
        if (status >= 500) return "internal";
        return "bad_data";
    }
}
