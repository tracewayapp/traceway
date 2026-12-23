package com.tracewayapp.traceway.monitoring;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The tables of Go's TestParseConnectionString and TestNormalizeBaseURL. */
class ConnectionStringTest {
    @ParameterizedTest
    @CsvSource({
            "tok@https://cloud.tracewayapp.com, https://cloud.tracewayapp.com",
            "tok@https://cloud.tracewayapp.com/, https://cloud.tracewayapp.com",
            "tok@https://cloud.tracewayapp.com/api, https://cloud.tracewayapp.com",
            "tok@https://cloud.tracewayapp.com/api/, https://cloud.tracewayapp.com",
            "tok@https://cloud.tracewayapp.com/api/report, https://cloud.tracewayapp.com",
            "tok@https://cloud.tracewayapp.com/api/report/, https://cloud.tracewayapp.com",
            "tok@cloud.tracewayapp.com, https://cloud.tracewayapp.com",
            "tok@cloud.tracewayapp.com/api/report, https://cloud.tracewayapp.com",
            "tok@http://localhost:8082/api/report, http://localhost:8082",
            "tok@localhost:8082, http://localhost:8082",
            "tok@http://api, http://api",
            "tok@http://api/report, http://api/report",
            "tok@http://api/api/report?x, http://api",
            "tok@https://corp.example/traceway/api/report, https://corp.example/traceway",
            "tok@https://cloud.tracewayapp.com/api/report?x=1, https://cloud.tracewayapp.com",
            "tok@https://example.com/traceway/api/otel/, https://example.com/traceway",
            "tok@127.0.0.1:8082, http://127.0.0.1:8082",
    })
    void parses(String text, String base) {
        assertEquals(new ConnectionString("tok", base), ConnectionString.parse(text));
    }

    @Test
    void ignoresSurroundingSpace() {
        assertEquals(new ConnectionString("tok", "https://cloud.tracewayapp.com"),
                ConnectionString.parse("  tok@https://cloud.tracewayapp.com/api/report  "));
    }

    @ParameterizedTest
    @ValueSource(strings = {"@https://cloud.tracewayapp.com", "tok", "tok@", "tok@ftp://host", "tok@http://:8080", "https://example.com"})
    void refuses(String text) {
        assertThrows(IllegalArgumentException.class, () -> ConnectionString.parse(text));
    }

    @ParameterizedTest
    @CsvSource({
            "https://cloud.tracewayapp.com/api/report, https://cloud.tracewayapp.com",
            "cloud.tracewayapp.com/, https://cloud.tracewayapp.com",
            "10.0.2.2:8082/api, http://10.0.2.2:8082",
            "[::1]:8082, http://[::1]:8082",
            "https://corp.example/traceway/, https://corp.example/traceway",
            "https://corp.example/traceway/api/otel, https://corp.example/traceway/api/otel",
    })
    void normalizesBaseUrl(String text, String base) {
        assertEquals(base, ConnectionString.normalizeBaseUrl(text));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "ftp://host", "https://"})
    void refusesBaseUrl(String text) {
        assertThrows(IllegalArgumentException.class, () -> ConnectionString.normalizeBaseUrl(text));
    }
}
