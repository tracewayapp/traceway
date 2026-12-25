package com.tracewayapp.traceway.services.telemetry;

import com.tracewayapp.traceway.dto.telemetry.SessionTimelineResponse;
import com.tracewayapp.traceway.dto.telemetry.SessionTimelineResponse.Action;
import com.tracewayapp.traceway.dto.telemetry.SessionTimelineResponse.Line;
import com.tracewayapp.traceway.json.JsonValues;
import com.tracewayapp.traceway.models.telemetry.LogRecord;
import com.tracewayapp.traceway.models.telemetry.SessionRequest;
import com.tracewayapp.traceway.repositories.telemetry.Breadcrumbs;
import com.tracewayapp.traceway.util.Strings;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Turns log records and client spans into the rows of the replay player. */
final class SessionTimeline {
    private SessionTimeline() {}

    private static final int MAX_EVENT_ATTRIBUTES = 20;
    private static final Set<String> SKIPPED = Set.copyOf(Breadcrumbs.SKIPPED_EVENTS);

    /** What the SDKs stamp on every record: context, not the event's own data. */
    private static final Set<String> CONTEXT = Set.of("session.id", "event.name", "url", "path", "referrer", "userAgent",
            "language", "platform", "viewport", "screen", "timezone", "traceway.session.started_at", "traceway.capture.ids",
            "app.screen.name", "app.screen.route", "app.screen.previous", "app.screen.duration_ms");

    /**
     * The data of a click row and the attributes it comes from. The app SDKs report a tap as a click and add what the control
     * shows and the screen it was on.
     */
    private static final Map<String, String> CLICK = Map.of("selector", "browser.css_selector", "tag", "browser.tag_name", "id",
            "app.widget.id", "text", "app.widget.text", "label", "app.widget.label", "screen", "app.screen.name");

    /**
     * Cuts both reads back to the part of the window each returned in full. When one stopped at the limit, rows of the other
     * beyond that point would sit next to a silent stretch of the first.
     */
    static SessionTimelineResponse of(Breadcrumbs query, List<LogRecord> records, List<SessionRequest> requests) {
        List<Instant> bounds = Stream.of(bound(query, records, LogRecord::timestamp),
                bound(query, requests, SessionRequest::startTime)).flatMap(List::stream).sorted().toList();
        if (bounds.isEmpty()) {
            return of(records, requests, false);
        }
        Instant bound = query.newest() ? bounds.getLast() : bounds.getFirst();
        return of(covered(query, records, LogRecord::timestamp, bound),
                covered(query, requests, SessionRequest::startTime, bound), true);
    }

    /** The time of the row a read reached last, when it stopped at the limit. Rows come oldest first either way. */
    private static <T> List<Instant> bound(Breadcrumbs query, List<T> rows, Function<T, Instant> time) {
        if (rows.size() < query.limit()) {
            return List.of();
        }
        return List.of(time.apply(query.newest() ? rows.getFirst() : rows.getLast()));
    }

    private static <T> List<T> covered(Breadcrumbs query, List<T> rows, Function<T, Instant> time, Instant bound) {
        return rows.stream().filter(row -> query.newest() ? !time.apply(row).isBefore(bound) : !time.apply(row).isAfter(bound))
                .toList();
    }

    static SessionTimelineResponse of(List<LogRecord> records, List<SessionRequest> requests, boolean truncated) {
        List<Line> logs = new ArrayList<>();
        List<Action> actions = new ArrayList<>();
        String lastUrl = "";
        for (LogRecord record : records) {
            Map<String, String> attributes = record.logAttributes() == null ? Map.of() : record.logAttributes();
            String event = attributes.getOrDefault("event.name", "");
            if (SKIPPED.contains(event)) {
                continue;
            }
            switch (event) {
                case "", "browser.console" -> logs.add(Line.of(record, level(record.severityNumber()), record.body()));
                case "exception" -> logs.add(Line.of(record, "error", exceptionMessage(attributes)));
                case "traceway.message" -> logs.add(Line.of(record, "info", record.body()));
                case "browser.navigation" -> {
                    String to = attributes.getOrDefault("url.full", "");
                    // For the first navigation of the window the SDKs name the screen it left.
                    String from = lastUrl.isEmpty() ? attributes.getOrDefault("navigation.from", "") : lastUrl;
                    actions.add(Action.navigation(record, navigation(attributes), from, to,
                            attributes.getOrDefault("app.screen.route", "")));
                    lastUrl = to;
                }
                case "browser.user_action.click" -> actions.add(Action.custom(record, "ui", "click", click(attributes)));
                case "traceway.action" -> actions.add(Action.custom(record,
                        attributes.getOrDefault("traceway.action.category", ""),
                        attributes.getOrDefault("traceway.action.name", ""),
                        JsonValues.map(attributes.getOrDefault("traceway.action.data", ""))));
                default -> actions.add(Action.custom(record, "event", event, ownAttributes(attributes)));
            }
        }
        Set<String> seen = new HashSet<>();
        requests.stream().filter(request -> seen.add(request.spanId())).map(Action::network).forEach(actions::add);
        actions.sort(Comparator.comparing(Action::timestamp));
        return new SessionTimelineResponse(logs, actions, truncated);
    }

    private static Map<String, String> click(Map<String, String> attributes) {
        Map<String, String> data = new TreeMap<>();
        CLICK.forEach((key, attribute) -> {
            String value = attributes.getOrDefault(attribute, "");
            if (!value.isEmpty()) {
                data.put(key, value);
            }
        });
        return data;
    }

    /** The first by name, so that a wide event reads the same on every load. */
    private static Map<String, String> ownAttributes(Map<String, String> attributes) {
        return attributes.entrySet().stream().filter(entry -> !CONTEXT.contains(entry.getKey())).sorted(Map.Entry.comparingByKey())
                .limit(MAX_EVENT_ATTRIBUTES)
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue, (a, b) -> a, TreeMap::new));
    }

    /** Type and message, and for a hang the process did not survive that it was fatal. */
    private static String exceptionMessage(Map<String, String> attributes) {
        String message = Stream.of("exception.type", "exception.message")
                .map(key -> Strings.trimSpace(attributes.getOrDefault(key, ""))).filter(part -> !part.isEmpty())
                .collect(Collectors.joining(": "));
        return "true".equals(attributes.get("app.hang.fatal")) ? message + " (fatal, the app was terminated)" : message;
    }

    /** The type is only there when the browser's Navigation API reports one, so a full page load has none. */
    private static String navigation(Map<String, String> attributes) {
        String type = attributes.getOrDefault("browser.navigation.type", "");
        if (!type.isEmpty()) {
            return type;
        }
        if ("true".equals(attributes.get("browser.navigation.hash_change"))) {
            return "hash";
        }
        return "true".equals(attributes.get("browser.navigation.same_document")) ? "push" : "load";
    }

    private static String level(int severity) {
        if (severity >= 17) {
            return "error";
        }
        if (severity >= 13) {
            return "warn";
        }
        return severity > 0 && severity < 9 ? "debug" : "info";
    }
}
