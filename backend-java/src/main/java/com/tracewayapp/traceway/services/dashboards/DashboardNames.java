package com.tracewayapp.traceway.services.dashboards;

import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.dashboards.Dashboard;
import com.tracewayapp.traceway.util.Quoting;
import com.tracewayapp.traceway.util.Strings;
import com.tracewayapp.traceway.util.TextFormat;
import java.util.List;
import java.util.function.Predicate;

/** The names of dashboards, which are unique in an organization whatever their case. */
final class DashboardNames {
    /** In characters. */
    static final int MAX_LENGTH = 100;
    static final String TAKEN = "A dashboard with this name already exists.";

    private DashboardNames() {}

    /** The name a person typed without the blanks around it, refused when it is empty or too long. */
    static String valid(String typed) {
        String name = Strings.trimSpace(typed);
        if (name.isEmpty()) {
            throw ApiException.invalid("Name is required.");
        }
        if (TextFormat.runeCount(name) > MAX_LENGTH) {
            throw ApiException.invalid("Name must be 100 characters or fewer.");
        }
        return name;
    }

    static boolean isTaken(List<Dashboard> dashboards, String name) {
        return dashboards.stream().anyMatch(dashboard -> dashboard.name().equalsIgnoreCase(name));
    }

    static String taken(String name) {
        return "A dashboard named " + Quoting.quote(name) + " already exists.";
    }

    /** The name with the suffix added as often as it takes; refused with {@code problem} past 100 bytes. */
    static String free(List<Dashboard> dashboards, String wanted, String suffix, String problem) {
        String name = wanted;
        while (isTaken(dashboards, name)) {
            name += suffix;
            if (Strings.utf8Length(name) > MAX_LENGTH) {
                throw ApiException.invalid(problem);
            }
        }
        return name;
    }

    /**
     * The name of a dashboard installed for a project. When the template's name is taken the dashboard is named after its
     * project, and numbered only when that is taken too or there is no project.
     */
    static String forProject(Predicate<String> isTaken, String templateName, String projectName) {
        String name = TextFormat.truncateRunes(Strings.trimSpace(templateName), MAX_LENGTH);
        if (!isTaken.test(name)) {
            return name;
        }
        String project = Strings.trimSpace(projectName);
        if (!project.isEmpty()) {
            name = Strings.trimSpace(TextFormat.truncateRunes(name + " · " + project, MAX_LENGTH));
            if (!isTaken.test(name)) {
                return name;
            }
        }
        String stem = name;
        for (int number = 2; ; number++) {
            String suffix = " " + number;
            name = TextFormat.truncateRunes(stem, MAX_LENGTH - suffix.length()) + suffix;
            if (!isTaken.test(name)) {
                return name;
            }
        }
    }
}
