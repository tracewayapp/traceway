package com.tracewayapp.traceway.dashboards;

import com.tracewayapp.traceway.dashboards.DashboardModels.Dashboard;
import com.tracewayapp.traceway.dashboards.DashboardModels.Definition;
import com.tracewayapp.traceway.dashboards.DashboardModels.Widget;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.queries.widget.WidgetQueries;
import com.tracewayapp.traceway.util.GoFormat;
import com.tracewayapp.traceway.util.GoStrings;
import java.io.IOException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/** Reading, checking and writing dashboard documents ({@code services/dashboards}). */
public final class Definitions {
    private Definitions() {}

    public static final int SCHEMA_VERSION = 1;
    static final int MAX_NAME_LENGTH = 100;
    static final int MAX_WIDGETS = 100;
    static final int MAX_CONFIG_BYTES = 32 * 1024;
    private static final int MAX_WIDGET_ID_LENGTH = 20;

    static final String DEFAULT_WIDGET_TYPE = "line_chart";
    private static final List<String> WIDGET_TYPES = List.of("line_chart", "area_chart", "stacked_area", "bar_chart",
            "single_value", "gauge", "table", "rating_bar", "breakdown_table");
    /** These widgets need distribution buckets per group, which query sources lack. */
    private static final Set<String> METRIC_ONLY_TYPES = Set.of("rating_bar", "breakdown_table");

    static final String WIDGET_TYPE_PROBLEM = "Widget type must be one of: " + String.join(", ", WIDGET_TYPES) + ".";
    static final String VERSION_PROBLEM =
            "Unsupported dashboard schemaVersion. This server supports schemaVersion " + SCHEMA_VERSION + ".";
    static final String TOO_MANY_WIDGETS = "A dashboard can have at most 100 widgets.";
    static final String CONFIG_TOO_LARGE = "Widget configuration is too large.";

    private static final Pattern WIDGET_ID = Pattern.compile("[A-Za-z0-9_-]+");
    private static final SecureRandom RANDOM = new SecureRandom();

    /** A document written by a newer server. */
    static final class UnsupportedVersionException extends IOException {
        UnsupportedVersionException(int version) {
            super("unsupported dashboard schemaVersion " + version + ", this server supports schemaVersion " + SCHEMA_VERSION);
        }
    }

    /** What the user must change about a widget. */
    static final class InvalidWidgetException extends Exception {
        InvalidWidgetException(String message) {
            super(message, null, false, false);
        }
    }

    static boolean supportedVersion(int version) {
        return version == 0 || version == SCHEMA_VERSION;
    }

    static boolean isWidgetType(String type) {
        return WIDGET_TYPES.contains(type);
    }

    /** An absent document is an empty dashboard. */
    public static Definition parse(RawJson raw) throws IOException {
        Definition d = raw == null || raw.text().isEmpty() ? new Definition(0, null) : RawJson.decode(raw, Definition.class);
        if (!supportedVersion(d.schemaVersion())) {
            throw new UnsupportedVersionException(d.schemaVersion());
        }
        return new Definition(SCHEMA_VERSION, d.widgets() == null ? List.of() : present(d.widgets()));
    }

    /** A null in the list is a widget without fields, as encoding/json reads it. */
    private static List<Widget> present(List<Widget> widgets) {
        return widgets.stream().map(w -> w == null ? new Widget("", "", "", null) : w).toList();
    }

    /** A stored document; one that does not parse is a server error. */
    static Definition stored(Dashboard dashboard) {
        try {
            return parse(dashboard.definition());
        } catch (IOException e) {
            throw new IllegalStateException(
                    "failed to parse definition of dashboard " + dashboard.id() + ": " + e.getMessage(), e);
        }
    }

    public static RawJson write(List<Widget> widgets) {
        return RawJson.of(new Definition(SCHEMA_VERSION, widgets));
    }

    /** The widgets trimmed and with their defaults filled in. */
    static List<Widget> checked(List<Widget> widgets) throws InvalidWidgetException {
        if (widgets.size() > MAX_WIDGETS) {
            throw new InvalidWidgetException(TOO_MANY_WIDGETS);
        }
        List<Widget> out = new ArrayList<>(widgets.size());
        for (Widget w : present(widgets)) {
            String title = GoStrings.trimSpace(w.title());
            if (title.isEmpty()) {
                throw new InvalidWidgetException("Every widget needs a title.");
            }
            String type = typeOrDefault(w.widgetType());
            if (!isWidgetType(type)) {
                throw new InvalidWidgetException(WIDGET_TYPE_PROBLEM);
            }
            RawJson config = w.config() == null ? RawJson.EMPTY_OBJECT : w.config();
            checkConfig(type, config);
            out.add(new Widget(w.id(), title, type, config));
        }
        return out;
    }

    static String typeOrDefault(String type) {
        String trimmed = GoStrings.trimSpace(type);
        return trimmed.isEmpty() ? DEFAULT_WIDGET_TYPE : trimmed;
    }

    private record Config(List<Source> sources) {
        private record Source(String type, String name, String query, boolean instant) {}
    }

    static void checkConfig(String widgetType, RawJson raw) throws InvalidWidgetException {
        if (raw.bytes().length > MAX_CONFIG_BYTES) {
            throw new InvalidWidgetException(CONFIG_TOO_LARGE);
        }
        Config config;
        try {
            config = RawJson.decode(raw, Config.class);
        } catch (IOException e) {
            throw new InvalidWidgetException("Invalid widget configuration.");
        }
        boolean charted = false;
        for (Config.Source s : config.sources() == null ? List.<Config.Source>of() : config.sources()) {
            if (s == null) {
                continue;
            }
            if (WidgetQueries.isQuerySource(s.type())) {
                if (METRIC_ONLY_TYPES.contains(widgetType)) {
                    throw new InvalidWidgetException("Rating Bar and Breakdown Table widgets take metric sources only.");
                }
                String problem = WidgetQueries.validate(s.type(), s.query());
                if (!problem.isEmpty()) {
                    throw new InvalidWidgetException(problem);
                }
                charted = true;
            } else if (!GoStrings.trimSpace(s.name()).isEmpty()) {
                charted = true;
            }
        }
        if (!charted) {
            throw new InvalidWidgetException("Please select a Metric.");
        }
    }

    /** Replaces every id that is missing, repeated or not usable in a URL. */
    public static List<Widget> withIds(List<Widget> widgets) {
        Set<String> seen = new HashSet<>();
        List<Widget> out = new ArrayList<>(widgets.size());
        for (Widget w : widgets) {
            String id = w.id();
            boolean usable = id != null && !id.equals("reorder") && id.length() <= MAX_WIDGET_ID_LENGTH
                    && WIDGET_ID.matcher(id).matches() && !seen.contains(id);
            if (!usable) {
                id = newWidgetId(seen);
            }
            seen.add(id);
            out.add(usable ? w : w.withId(id));
        }
        return out;
    }

    public static String newWidgetId(Set<String> taken) {
        while (true) {
            byte[] b = new byte[4];
            RANDOM.nextBytes(b);
            String id = "w_" + HexFormat.of().formatHex(b);
            if (!taken.contains(id)) {
                return id;
            }
        }
    }

    /**
     * The name of a dashboard installed for a project. Names are unique per organization, so when the template's name
     * is taken the dashboard is named after its project, and numbered only when that is taken too or there is no project.
     */
    static String uniqueName(Predicate<String> taken, String base, String projectName, int maxRunes) {
        String name = GoFormat.truncateRunes(GoStrings.trimSpace(base), maxRunes);
        if (!taken.test(name)) {
            return name;
        }
        String project = GoStrings.trimSpace(projectName);
        if (!project.isEmpty()) {
            name = GoStrings.trimSpace(GoFormat.truncateRunes(name + " · " + project, maxRunes));
            if (!taken.test(name)) {
                return name;
            }
        }
        String stem = name;
        for (int n = 2; ; n++) {
            String suffix = " " + n;
            name = GoFormat.truncateRunes(stem, maxRunes - suffix.length()) + suffix;
            if (!taken.test(name)) {
                return name;
            }
        }
    }
}
