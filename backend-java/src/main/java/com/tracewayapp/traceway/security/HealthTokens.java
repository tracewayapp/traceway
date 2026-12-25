package com.tracewayapp.traceway.security;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.web.ApiRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;

/** Compares the token of the deep health check with {@code HEALTH_DEEP_TOKEN}; without one the check is off. */
@Component
class HealthTokens {
    private final String expected;

    HealthTokens(Config config) {
        this.expected = config.security().healthToken();
    }

    void require(ApiRequest request) {
        if (expected.isEmpty()) {
            throw new ApiException(401, "The deep health endpoint is disabled: set HEALTH_DEEP_TOKEN");
        }
        if (!sameSecret(request.header(HttpHeaders.AUTHORIZATION), "Bearer " + expected)) {
            throw new ApiException(401, "Invalid health token");
        }
    }

    /** Takes as long for a near miss as for a wild guess. */
    static boolean sameSecret(String given, String expected) {
        return MessageDigest.isEqual(given.getBytes(StandardCharsets.UTF_8), expected.getBytes(StandardCharsets.UTF_8));
    }
}
