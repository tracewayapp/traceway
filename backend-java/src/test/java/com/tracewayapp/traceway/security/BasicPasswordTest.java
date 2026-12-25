package com.tracewayapp.traceway.security;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BasicPasswordTest {
    private static String encoded(String credentials) {
        return Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8));
    }

    @ParameterizedTest
    @CsvSource({"Basic, grafana:twp_1, twp_1", "bAsIc, :twp_1, twp_1", "Basic, grafana:a:b, a:b"})
    void isTheToken(String scheme, String credentials, String token) {
        assertEquals(Optional.of(token), Authentication.password(scheme + " " + encoded(credentials)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"grafana", "grafana:", ""})
    void isMissing(String credentials) {
        assertEquals(Optional.empty(), Authentication.password("Basic " + encoded(credentials)));
    }

    @Test
    void isNoPartOfOtherCredentials() {
        assertEquals(Optional.empty(), Authentication.password("Bearer twp_1"));
        assertEquals(Optional.empty(), Authentication.password("Basic not base64"));
        assertEquals(Optional.empty(), Authentication.password(""));
    }
}
