package com.tracewayapp.traceway.mcp.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.tracewayapp.traceway.json.GoJson;

import com.tracewayapp.traceway.util.GoStrings;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** A request the API refused or that never reached it, classified with the codes the CLI prints. */
public final class ApiException extends Exception {
    private final String code;
    private final String hint;

    private ApiException(String code, String message, String hint) {
        super(message, null, false, false);
        this.code = code;
        this.hint = hint;
    }

    public String code() {
        return code;
    }

    /** What to do about it, or empty. */
    public String hint() {
        return hint;
    }

    public static ApiException internal(String message) {
        return new ApiException("internal", message, "");
    }

    public static ApiException notFound() {
        return new ApiException("not_found", "resource not found", "");
    }

    static ApiException unreachable(String message) {
        return new ApiException("connection_failed", message, "check that the Traceway URL is reachable and the network is up");
    }

    static ApiException of(ApiTransport.Response response) {
        return switch (response.status()) {
            case 401 -> new ApiException("token_expired", "session expired or invalid",
                    "the access token was rejected; re-authenticate this MCP connection from your client"
                            + " (OAuth clients refresh automatically; PAT setups need a new token)");
            case 403 -> new ApiException("forbidden", refusal(response.body()), "");
            case 404 -> notFound();
            case 429 -> new ApiException("rate_limited", "rate limit exceeded — slow down or retry later", "");
            default -> {
                String body = GoStrings.trimSpace(new String(response.body(), StandardCharsets.UTF_8));
                yield new ApiException(response.status() >= 500 ? "server_error" : "api_error",
                        "traceway API error: status " + response.status() + (body.isEmpty() ? "" : ": " + body), "");
            }
        };
    }

    private static String refusal(byte[] body) {
        try {
            JsonNode error = GoJson.tree(body).path("error");
            if (error.isTextual() && !error.textValue().isEmpty()) {
                return error.textValue();
            }
        } catch (IOException e) {
            // not the API's own answer
        }
        return "permission denied";
    }

    /** AI SRE exists only on Traceway Cloud: a server without it answers its routes as unknown paths. */
    public ApiException asAiSreAnswer() {
        return code.equals("not_found")
                ? new ApiException("not_available", "AI SRE is not available on this server", "") : this;
    }
}
