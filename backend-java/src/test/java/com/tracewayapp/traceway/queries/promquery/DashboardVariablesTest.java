package com.tracewayapp.traceway.queries.promquery;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tracewayapp.traceway.queries.QueryError;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class DashboardVariablesTest {
    private static final Duration MINUTE = Duration.ofMinutes(1);
    private static final Duration HOUR = Duration.ofHours(1);

    @Test
    void expandsTheVariables() {
        assertEquals("x[4m] 1m 1m 60000 1h 3600 3600000 240000 {a=~\"b$\"}", PromQuery.expandVariables(
            "x[$__rate_interval] $__interval ${__interval} $__interval_ms $__range $__range_s ${__range_ms} $__rate_interval_ms {a=~\"b$\"}",
            MINUTE, HOUR));
        assertEquals("x / $__range_ms_test + 3600000", PromQuery.expandVariables("x / $__range_ms_test + $__range_ms", MINUTE, HOUR));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        up{instance=~"$instance"}                                        | $instance
        up{instance=~"${instance}"}                                      | $instance
        up{instance=~"[[instance]]"}                                     | $instance
        x / $__range_ms_test                                             | $__range_ms_test
        {"$__range_ms_test"}                                             | $__range_ms_test
        count_values("$host", x)                                         | $host
        label_replace(up{a="$instance"}, "dst", "$1", "src", "(.*)")     | $instance
        """)
    void otherVariablesAreAnError(String query, String variable) {
        QueryError error = assertThrows(QueryError.class, () -> PromQuery.parseDashboard(query));
        assertEquals(variable + " is not a variable a dashboard has; use $__interval, $__rate_interval or $__range", error.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "rate(x[$__rate_interval]) / $__range_s",
        "label_replace(up, \"dst\", \"${host}\", \"src\", \"(?P<host>.*)\")",
        "label_replace(up, \"dst\", \"$1-$host\", \"src\", \"(?P<host>.*)\")"})
    void knownVariablesAndGroupNamesParse(String query) {
        assertDoesNotThrow(() -> PromQuery.parseDashboard(query));
    }

    @Test
    void theLengthLimitIsThatOfTheQueryAsWritten() {
        Duration range = Duration.ofDays(400).plusHours(1).plusMinutes(1).plusSeconds(1);
        String term = " + rate(x[$__range])";
        String query = "vector(1)" + term.repeat((PromQuery.MAX_QUERY_LENGTH - 20) / term.length());
        assertDoesNotThrow(() -> PromQuery.parseDashboard(query, MINUTE, range));
        assertTrue(PromQuery.expandVariables(query, MINUTE, range).length() > PromQuery.MAX_QUERY_LENGTH);
        assertThrows(QueryError.class, () -> PromQuery.parseDashboard(query + " ".repeat(PromQuery.MAX_QUERY_LENGTH), MINUTE, HOUR));
    }

    @Test
    void aLongQueryIsRefusedBeforeItIsParsed() {
        String nested = "(".repeat(PromQuery.MAX_QUERY_LENGTH) + "1" + ")".repeat(PromQuery.MAX_QUERY_LENGTH);
        assertTimeout(Duration.ofSeconds(1), () -> {
            assertEquals("the query is 32769 bytes long; a query may be at most 16384",
                assertThrows(QueryError.class, () -> PromQuery.parseDashboard(nested)).getMessage());
            assertThrows(QueryError.class, () -> PromQuery.parse(nested));
            assertThrows(QueryError.class, () -> PromQuery.parseSelector("{a=\"" + "x".repeat(PromQuery.MAX_QUERY_LENGTH) + "\"}"));
        });
    }
}
