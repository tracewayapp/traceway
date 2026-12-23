package com.tracewayapp.traceway.agentauth;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.GoUrl;
import com.tracewayapp.traceway.http.binding.Binder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * {@code models.TokenRequest}, bound like gin's {@code ShouldBind}: JSON when the request says so (the CLI), else form
 * parameters from the body and the query string (RFC 6749 section 3.2, what standard OAuth clients send).
 */
record TokenRequest(@JsonProperty("grant_type") String grantType,
                    @JsonProperty("device_code") String deviceCode,
                    @JsonProperty("refresh_token") String refreshToken,
                    @JsonProperty("client_id") String clientId,
                    String code,
                    @JsonProperty("code_verifier") String codeVerifier,
                    @JsonProperty("redirect_uri") String redirectUri,
                    String resource) {

    private static final TokenRequest EMPTY = new TokenRequest("", "", "", "", "", "", "", "");

    /** Null when the parameters cannot be read. */
    static TokenRequest bind(Ctx c) {
        try {
            if (c.contentType().equals("application/json")) {
                return c.bindJson(TokenRequest.class);
            }
            String body = c.contentType().equals("application/x-www-form-urlencoded") ? new String(c.body(), StandardCharsets.UTF_8) : "";
            String query = c.rawQuery() == null ? "" : c.rawQuery();
            if (!wellFormed(body) || !wellFormed(query)) {
                return null;
            }
            return of(GoUrl.parseQuery(body), GoUrl.parseQuery(query));
        } catch (Binder.BindException | IOException e) {
            return null;
        }
    }

    /** For endpoints where every parameter is optional: unreadable parameters count as absent. */
    static TokenRequest bindLenient(Ctx c) {
        TokenRequest request = bind(c);
        return request == null ? EMPTY : request;
    }

    private static TokenRequest of(Map<String, List<String>> body, Map<String, List<String>> query) {
        return new TokenRequest(first(body, query, "grant_type"), first(body, query, "device_code"),
                first(body, query, "refresh_token"), first(body, query, "client_id"), first(body, query, "code"),
                first(body, query, "code_verifier"), first(body, query, "redirect_uri"), first(body, query, "resource"));
    }

    private static String first(Map<String, List<String>> body, Map<String, List<String>> query, String name) {
        List<String> values = body.containsKey(name) ? body.get(name) : query.get(name);
        return values == null ? "" : values.getFirst();
    }

    /** {@code url.ParseQuery} without an error: no semicolons, no broken escapes. */
    private static boolean wellFormed(String form) {
        for (String pair : form.split("&")) {
            if (pair.contains(";")) {
                return false;
            }
            try {
                GoUrl.queryUnescape(pair);
            } catch (GoUrl.EscapeException e) {
                return false;
            }
        }
        return true;
    }
}
