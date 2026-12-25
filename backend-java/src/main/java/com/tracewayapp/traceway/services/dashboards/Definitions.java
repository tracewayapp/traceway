package com.tracewayapp.traceway.services.dashboards;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.dto.dashboards.WidgetRequest;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.dashboards.Dashboard;
import com.tracewayapp.traceway.models.dashboards.DashboardDefinition;
import com.tracewayapp.traceway.models.dashboards.Widget;
import com.tracewayapp.traceway.services.metrics.widget.WidgetQueries;
import com.tracewayapp.traceway.util.Strings;
import java.io.IOException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;

/** Reading, checking and writing the document of a dashboard, which holds its widgets. */
public final class Definitions {
    private Definitions() {}

    static final int SCHEMA_VERSION = 1;
    static final int MAX_WIDGETS = 100;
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
    public static DashboardDefinition parse(@Nullable RawJson raw) throws IOException {
        if (raw == null || raw.text().isEmpty()) {
            return new DashboardDefinition(SCHEMA_VERSION, List.of());
        }
        DashboardDefinition definition;
        try {
            definition = RawJson.decode(raw, DashboardDefinition.class);
        } catch (JacksonException e) {
            throw new IOException(e.getMessage(), e);
        }
        if (!supportedVersion(definition.schemaVersion())) {
            throw new UnsupportedVersionException(definition.schemaVersion());
        }
        return new DashboardDefinition(SCHEMA_VERSION, definition.widgets() == null ? List.of() : present(definition.widgets()));
    }

    /** A null in the list is a widget without fields. */
    private static List<Widget> present(List<Widget> widgets) {
        return widgets.stream().map(w -> w == null ? new Widget("", "", "", null) : w).toList();
    }

    /** A stored document; one that does not parse is a server error. */
    static DashboardDefinition stored(Dashboard dashboard) {
        try {
            return parse(dashboard.definition());
        } catch (IOException e) {
            throw new IllegalStateException(
                    "failed to parse definition of dashboard " + dashboard.id() + ": " + e.getMessage(), e);
        }
    }

    /** How many widgets a document has; 0, and a line in the log, for one that cannot be read. */
    static int countWidgets(RawJson definition, String owner) {
        try {
            return parse(definition).widgets().size();
        } catch (IOException e) {
            Log.error("failed to parse definition of " + owner, e);
            return 0;
        }
    }

    public static RawJson write(List<Widget> widgets) {
        return RawJson.of(new DashboardDefinition(SCHEMA_VERSION, widgets));
    }

    /** The widgets trimmed and with their defaults filled in. */
    static List<Widget> checked(List<Widget> widgets) throws InvalidWidgetException {
        if (widgets.size() > MAX_WIDGETS) {
            throw new InvalidWidgetException(TOO_MANY_WIDGETS);
        }
        List<Widget> out = new ArrayList<>(widgets.size());
        for (Widget w : present(widgets)) {
            String title = Strings.trimSpace(w.title());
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
        String trimmed = Strings.trimSpace(type);
        return trimmed.isEmpty() ? DEFAULT_WIDGET_TYPE : trimmed;
    }

    private record Config(List<Source> sources) {
        private record Source(String type, String name, String query, boolean instant) {}
    }

    /** Checks that the widget draws something its type can draw. */
    static void checkConfig(String widgetType, @Nullable RawJson raw) throws InvalidWidgetException {
        if (raw != null && raw.bytes().length > WidgetRequest.MAX_CONFIG_BYTES) {
            throw new InvalidWidgetException(WidgetRequest.CONFIG_TOO_LARGE);
        }
        Config config;
        try {
            config = RawJson.decode(raw, Config.class);
        } catch (JacksonException e) {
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
            } else if (!Strings.trimSpace(s.name()).isEmpty()) {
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
}
