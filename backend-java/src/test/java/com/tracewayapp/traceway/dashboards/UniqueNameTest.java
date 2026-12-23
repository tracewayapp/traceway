package com.tracewayapp.traceway.dashboards;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class UniqueNameTest {
    private static Predicate<String> taken(List<String> names) {
        return name -> names.stream().anyMatch(name::equalsIgnoreCase);
    }

    @ParameterizedTest
    @CsvSource({
        "'',                                                        Mobile Performance, Android App, Mobile Performance",
        "Mobile Performance,                                        Mobile Performance, Android App, Mobile Performance · Android App",
        "mobile performance,                                        Mobile Performance, iOS App,     Mobile Performance · iOS App",
        "Mobile Performance|Mobile Performance · Android App,       Mobile Performance, Android App, Mobile Performance · Android App 2",
        "Web Performance,                                           Web Performance,    ' ',         Web Performance 2",
        "Web Performance|Web Performance 2,                         Web Performance,    '',          Web Performance 3"})
    void namesTheProjectThenCounts(String taken, String base, String project, String expected) {
        assertEquals(expected, Definitions.uniqueName(taken(List.of(taken.split("\\|"))), base, project, 100));
    }

    @Test
    void staysWithinTheLimit() {
        String project = "é".repeat(120);
        String first = Definitions.uniqueName(taken(List.of("Mobile Performance")), "Mobile Performance", project, 100);
        assertEquals(100, first.codePointCount(0, first.length()));
        assertTrue(first.startsWith("Mobile Performance · é"));
        String second = Definitions.uniqueName(taken(List.of("Mobile Performance", first)), "Mobile Performance", project, 100);
        assertEquals(100, second.codePointCount(0, second.length()));
        assertTrue(second.endsWith(" 2"));
    }
}
