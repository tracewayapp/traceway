package com.tracewayapp.traceway.services.telemetry;

import com.tracewayapp.traceway.controllers.TelemetryDatabase;
import com.tracewayapp.traceway.dto.telemetry.SessionTimelineResponse;
import com.tracewayapp.traceway.models.telemetry.LogRecord;
import com.tracewayapp.traceway.models.telemetry.SessionRequest;
import com.tracewayapp.traceway.repositories.telemetry.Breadcrumbs;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionTimelineTest {
    private static final Instant TEN = Instant.parse("2026-11-01T10:00:00Z");
    private static final UUID PROJECT = new UUID(0, 1);

    private static LogRecord event(String name, int second, Map<String, String> attributes) {
        return TelemetryDatabase.event(PROJECT, "s", name, TEN.plusSeconds(second), attributes);
    }

    private static SessionRequest request(int second, String status) {
        return new SessionRequest("", "span-" + second + status, "GET", TEN.plusSeconds(second), 1, 0, "", "", status, "");
    }

    private static List<Integer> numbers(String text) {
        return text == null ? List.of() : Stream.of(text.split(" ")).map(Integer::valueOf).toList();
    }

    private static <T> String seconds(List<T> rows, Function<T, Instant> time) {
        return rows.stream().map(row -> "" + (time.apply(row).getEpochSecond() - TEN.getEpochSecond())).collect(Collectors.joining(" "));
    }

    /** Past the limit both reads are cut to the time each of them covers in full. */
    @ParameterizedTest
    @CsvSource({
        "true, 1 5, 2, 1 5, 2, false",
        "true, 6 7 8, 1 6, 6 7 8, 6, true",
        "true, 4 5 6, 5 7 9, 5 6, 5 7 9, true",
        "false, 1 8, 0 2 4, 1, 0 2 4, true",
        "false, 1 2 3, 0 1 5, 1 2 3, 0 1, true"})
    void trimsToTheCoveredWindow(boolean newest, String logs, String requests, String wantLogs, String wantRequests, boolean truncated) {
        SessionTimelineResponse timeline = SessionTimeline.of(new Breadcrumbs(PROJECT, "s", TEN, TEN.plusSeconds(60), 3, newest),
                numbers(logs).stream().map(second -> event("", second, Map.of())).toList(),
                numbers(requests).stream().map(second -> request(second, "")).toList());
        assertEquals(wantLogs, seconds(timeline.logs(), SessionTimelineResponse.Line::timestamp));
        assertEquals(wantRequests, seconds(timeline.actions(), SessionTimelineResponse.Action::timestamp));
        assertEquals(truncated, timeline.truncated());
    }

    private static SessionTimelineResponse of(LogRecord... records) {
        return SessionTimeline.of(List.of(records), List.of(), false);
    }

    @Test
    void keepsWhatATapShows() {
        String click = "browser.user_action.click";
        SessionTimelineResponse timeline = of(
                event(click, 0, Map.of("browser.css_selector", "#checkout .pay", "browser.tag_name", "button", "url.full", "https://a/b")),
                event(click, 1, Map.of("browser.css_selector", "MaterialButton#pay", "browser.tag_name", "MaterialButton",
                        "app.widget.name", "MaterialButton", "app.widget.id", "pay", "app.widget.text", "Pay now", "app.widget.label",
                        "Pay", "app.screen.name", "/CheckoutActivity", "app.screen.coordinate.x", "120")),
                event(click, 2, Map.of("browser.css_selector", "UIButton[label=\"Delete\"]", "browser.tag_name", "UIButton",
                        "app.widget.label", "Delete", "app.widget.text", "")));
        assertEquals(List.of(Map.of("selector", "#checkout .pay", "tag", "button"),
                Map.of("selector", "MaterialButton#pay", "tag", "MaterialButton", "id", "pay", "text", "Pay now", "label", "Pay",
                        "screen", "/CheckoutActivity"),
                Map.of("selector", "UIButton[label=\"Delete\"]", "tag", "UIButton", "label", "Delete")),
                timeline.actions().stream().map(SessionTimelineResponse.Action::data).toList());
        assertTrue(timeline.actions().stream().allMatch(action -> action.category().equals("ui") && action.name().equals("click")));
    }

    @Test
    void leavesOutWhatDescribesTheSdk() {
        SessionTimelineResponse timeline = of(event("traceway.collection.health", 0,
                Map.of("traceway.collection.dropped", "12")));
        assertTrue(timeline.logs().isEmpty() && timeline.actions().isEmpty());
        assertTrue(Breadcrumbs.SKIPPED_EVENTS.contains("traceway.collection.health"));
    }

    @Test
    void anEventKeepsItsOwnAttributes() {
        String captures = "traceway.capture.ids";
        assertEquals(Map.of("cart.total", "30"), of(event("checkout", 0, Map.of(captures, "[\"0195\"]", "cart.total", "30")))
                .actions().getFirst().data());
        Map<String, String> wide = new TreeMap<>(Map.of(captures, "[]"));
        IntStream.range(0, 30).forEach(i -> wide.put("a%02d".formatted(i), "v"));
        assertEquals(new TreeSet<>(wide.keySet().stream().limit(20).toList()),
                new TreeSet<>(of(event("wide", 0, wide)).actions().getFirst().data().keySet()));
    }

    @Test
    void survivesMalformedRecords() {
        List<LogRecord> records = List.of(event("", 0, Map.of()), event("traceway.action", 0, Map.of("traceway.action.data", "[1,2]")),
                event("traceway.action", 0, Map.of("traceway.action.data", "{\"a\":")), event("browser.navigation", 0, Map.of()),
                event("exception", 0, Map.of()), event("browser.user_action.click", 0, Map.of()));
        SessionTimelineResponse timeline = SessionTimeline.of(records, List.of(request(0, "abc"), request(0, "99999999999999999999")),
                false);
        assertEquals(8, timeline.logs().size() + timeline.actions().size());
    }

    @Test
    void showsWhereANavigationCameFrom() {
        SessionTimelineResponse timeline = of(
                event("browser.navigation", 0, Map.of("url.full", "/orders/42", "browser.navigation.type", "push", "navigation.from",
                        "/orders", "app.screen.name", "/orders/:id", "app.screen.route", "/orders/:id")),
                event("browser.navigation", 1, Map.of("url.full", "/orders/42/pay", "navigation.from", "/somewhere-else")),
                event("cart.updated", 2, Map.of("cart.items", "3", "app.screen.name", "/orders/:id", "app.screen.previous", "/orders",
                        "app.screen.duration_ms", "1520", "viewport", "1440x900")));
        SessionTimelineResponse.Action first = timeline.actions().get(0);
        assertEquals(List.of("/orders", "/orders/42", "/orders/:id"), List.of(first.from(), first.to(), first.route()));
        assertEquals(List.of("/orders/42", ""), List.of(timeline.actions().get(1).from(), timeline.actions().get(1).route()));
        assertEquals(Map.of("cart.items", "3"), timeline.actions().get(2).data());
    }

    @Test
    void namesAppIssues() {
        String hang = "Main thread blocked for 7.8 s";
        SessionTimelineResponse timeline = of(
                event("exception", 0, Map.of("exception.type", "AppHang", "exception.message", hang)),
                event("exception", 1, Map.of("exception.type", "AppHang", "exception.message", hang, "app.hang.fatal", "true")),
                event("exception", 2, Map.of("exception.type", "WatchdogTermination")),
                event("exception", 3, Map.of("exception.type", "ApplicationNotResponding", "exception.message", " Input timed out ")),
                event("exception", 4, Map.of()));
        assertEquals(List.of("AppHang: " + hang, "AppHang: " + hang + " (fatal, the app was terminated)", "WatchdogTermination",
                "ApplicationNotResponding: Input timed out", ""), timeline.logs().stream().map(SessionTimelineResponse.Line::message).toList());
        assertTrue(timeline.logs().stream().allMatch(line -> line.level().equals("error")));
    }
}
