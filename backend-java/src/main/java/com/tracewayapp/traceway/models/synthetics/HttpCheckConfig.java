package com.tracewayapp.traceway.models.synthetics;

import java.util.List;
import java.util.Map;

/** {@code synthetic_checks.config} of an HTTP monitor. Any part may be null when the document leaves it out. */
public record HttpCheckConfig(String url, String method, Map<String, String> headers, Auth auth, String body,
                              String bodyContentType, boolean followRedirects, boolean skipTlsVerify, Assertions assertions) {
    public HttpCheckConfig {
        url = orEmpty(url);
        method = orEmpty(method);
        auth = auth == null ? new Auth("", "", "", "", "", "") : auth;
        body = orEmpty(body);
        bodyContentType = orEmpty(bodyContentType);
        assertions = assertions == null ? new Assertions(null, "", "", 0, 0) : assertions;
    }

    public record Auth(String type, String username, String password, String token, String headerName, String headerValue) {
        public Auth {
            type = orEmpty(type);
            username = orEmpty(username);
            password = orEmpty(password);
            token = orEmpty(token);
            headerName = orEmpty(headerName);
            headerValue = orEmpty(headerValue);
        }
    }

    public record Assertions(List<Integer> statusCodes, String bodyContains, String bodyRegex, int maxResponseTimeMs,
                             int tlsMinDaysRemaining) {
        public Assertions {
            bodyContains = orEmpty(bodyContains);
            bodyRegex = orEmpty(bodyRegex);
        }
    }

    public HttpCheckConfig withUrl(String newUrl) {
        return new HttpCheckConfig(newUrl, method, headers, auth, body, bodyContentType, followRedirects, skipTlsVerify,
                assertions);
    }

    private static String orEmpty(String text) {
        return text == null ? "" : text;
    }
}
