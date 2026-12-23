package com.tracewayapp.traceway.telemetry;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.tracewayapp.traceway.json.GoAny;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.telemetry.model.LogRecord;
import com.tracewayapp.traceway.telemetry.read.Breadcrumbs;
import com.tracewayapp.traceway.telemetry.read.SpanReads.SessionRequest;
import com.tracewayapp.traceway.util.GoStrings;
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

/** Log records and client spans as the log and action rows the replay player shows. */
record SessionTimeline(List<Line> logs, List<Action> actions, boolean truncated) {

    record Line(String type, Instant timestamp, String level, String message) {
        private static Line at(LogRecord record, String level, String message) {
            return new Line("log", record.timestamp(), level, message);
        }
    }

    record Action(String type, Instant timestamp, @OmitEmpty String method, @OmitEmpty String url,
                  @JsonInclude(JsonInclude.Include.NON_NULL) Long durationMs,
                  @JsonInclude(JsonInclude.Include.NON_NULL) Integer statusCode, @OmitEmpty String error,
                  @OmitEmpty String traceId, @OmitEmpty String spanId, @OmitEmpty String action, @OmitEmpty String from,
                  @OmitEmpty String to, @OmitEmpty String route, @OmitEmpty String category, @OmitEmpty String name,
                  @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, ?> data) {

        private static Action custom(LogRecord record, String category, String name, Map<String, ?> data) {
            return new Action("custom", record.timestamp(), "", "", null, null, "", "", "", "", "", "", "", category, name, data);
        }

        private static Action navigation(LogRecord record, String action, String from, String to, String route) {
            return new Action("navigation", record.timestamp(), "", "", null, null, "", "", "", action, from, to, route, "", "",
                    null);
        }

        private static Action network(SessionRequest request) {
            Integer status = status(request.httpStatus());
            String error = request.errorType();
            if (error.isEmpty() && status == null && request.statusCode() == SPAN_ERROR) {
                error = "failed";
            }
            return new Action("network", request.startTime(), request.method().isEmpty() ? request.name() : request.method(),
                    request.url(), request.duration() / 1_000_000, status, error, request.traceId(), request.spanId(), "", "", "",
                    "", "", "", null);
        }

        private static Integer status(String text) {
            try {
                return Integer.valueOf(text);
            } catch (NumberFormatException e) {
                return null;
            }
        }
    }

    private static final int SPAN_ERROR = 2;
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
    static SessionTimeline of(Breadcrumbs query, List<LogRecord> records, List<SessionRequest> requests) {
        List<Instant> bounds = Stream.of(bound(query, records, LogRecord::timestamp),
                bound(query, requests, SessionRequest::startTime)).flatMap(List::stream).sorted().toList();
        if (bounds.isEmpty()) {
            return of(records, requests, false);
        }
        Instant bound = query.newest() ? bounds.getLast() : bounds.getFirst();
        return of(covered(query, records, LogRecord::timestamp, bound), covered(query, requests, SessionRequest::startTime, bound),
                true);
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

    static SessionTimeline of(List<LogRecord> records, List<SessionRequest> requests, boolean truncated) {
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
                case "", "browser.console" -> logs.add(Line.at(record, level(record.severityNumber()), record.body()));
                case "exception" -> logs.add(Line.at(record, "error", exceptionMessage(attributes)));
                case "traceway.message" -> logs.add(Line.at(record, "info", record.body()));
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
                        attributes.getOrDefault("traceway.action.category", ""), attributes.getOrDefault("traceway.action.name", ""),
                        GoAny.map(attributes.getOrDefault("traceway.action.data", ""))));
                default -> actions.add(Action.custom(record, "event", event, ownAttributes(attributes)));
            }
        }
        Set<String> seen = new HashSet<>();
        requests.stream().filter(request -> seen.add(request.spanId())).map(Action::network).forEach(actions::add);
        actions.sort(Comparator.comparing(Action::timestamp));
        return new SessionTimeline(logs, actions, truncated);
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
                .map(key -> GoStrings.trimSpace(attributes.getOrDefault(key, ""))).filter(part -> !part.isEmpty())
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
