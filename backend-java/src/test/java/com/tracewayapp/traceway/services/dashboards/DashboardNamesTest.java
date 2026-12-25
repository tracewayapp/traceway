package com.tracewayapp.traceway.services.dashboards;

import java.util.List;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DashboardNamesTest {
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
        assertEquals(expected, DashboardNames.forProject(taken(List.of(taken.split("\\|"))), base, project));
    }

    @Test
    void staysWithinTheLimit() {
        String project = "é".repeat(120);
        String first = DashboardNames.forProject(taken(List.of("Mobile Performance")), "Mobile Performance", project);
        assertEquals(100, first.codePointCount(0, first.length()));
        assertTrue(first.startsWith("Mobile Performance · é"));
        String second = DashboardNames.forProject(taken(List.of("Mobile Performance", first)), "Mobile Performance", project);
        assertEquals(100, second.codePointCount(0, second.length()));
        assertTrue(second.endsWith(" 2"));
    }
}
