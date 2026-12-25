package com.tracewayapp.traceway.services.oncall;

import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.oncall.Layer;
import com.tracewayapp.traceway.models.oncall.OncallOverride;
import com.tracewayapp.traceway.models.oncall.Restriction;
import com.tracewayapp.traceway.models.oncall.ScheduleDefinition;
import com.tracewayapp.traceway.models.oncall.Shift;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Who is on call when, across rotations, restrictions, overrides and daylight saving changes. */
class ScheduleResolverTest {
    private static final ZoneId UTC = ZoneId.of("UTC");
    private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");

    private static Layer layer(String type, String handoff, int day, int interval, String start, List<Integer> users,
                               Restriction... restrictions) {
        return new Layer("l_1", "Primary", type, handoff, day, interval, start, users, List.of(restrictions));
    }

    private static Layer daily(String handoff, String start, Integer... users) {
        return layer("daily", handoff, 0, 0, start, List.of(users));
    }

    private static Layer weekly(Integer user, Restriction... restrictions) {
        return layer("weekly", "09:00", 1, 0, "2026-06-01", List.of(user), restrictions);
    }

    private static Restriction hours(String from, String to) {
        return new Restriction("daily", from, to, 0, 0);
    }

    private static Instant utc(String minute) {
        return LocalDateTime.parse(minute).atZone(UTC).toInstant();
    }

    private static Instant at(ZoneId zone, String minute) {
        return LocalDateTime.parse(minute).atZone(zone).toInstant();
    }

    /** Shifts as {@code user start..end}, in UTC. */
    private static List<String> text(List<Shift> shifts) {
        return shifts.stream().map(s -> s.userId() + " " + LocalDateTime.ofInstant(s.start(), UTC) + ".."
                + LocalDateTime.ofInstant(s.end(), UTC)).toList();
    }

    private static List<String> resolve(Layer layer, String from, String to) {
        return text(ScheduleResolver.layer(layer, UTC, utc(from), utc(to)));
    }

    @Test
    void rotatesFromItsAnchorInBothDirections() {
        assertEquals(List.of("1 2026-06-01T09:00..2026-06-02T09:00", "2 2026-06-02T09:00..2026-06-03T09:00",
                "3 2026-06-03T09:00..2026-06-04T09:00"),
                resolve(daily("09:00", "2026-06-01", 1, 2, 3), "2026-06-01T09:00", "2026-06-04T09:00"));
        assertEquals(List.of("2 2026-06-08T09:00..2026-06-09T09:00"),
                resolve(daily("09:00", "2026-06-10", 1, 2, 3), "2026-06-08T09:00", "2026-06-09T09:00"));
        // The first period reaches back to the handoff day before a Wednesday start.
        assertEquals(List.of("1 2026-06-01T09:00..2026-06-08T09:00", "2 2026-06-08T09:00..2026-06-15T09:00"),
                resolve(layer("weekly", "09:00", 1, 0, "2026-06-03", List.of(1, 2)), "2026-06-01T09:00", "2026-06-15T09:00"));
        assertEquals(List.of("7 2026-06-01T00:00..2026-06-04T00:00", "8 2026-06-04T00:00..2026-06-07T00:00"),
                resolve(layer("custom", "00:00", 0, 3, "2026-06-01", List.of(7, 8)), "2026-06-01T00:00", "2026-06-07T00:00"));
        assertEquals(List.of("5 2026-06-01T00:00..2026-06-08T00:00"),
                resolve(daily("09:00", "2026-06-01", 5), "2026-06-01T00:00", "2026-06-08T00:00"));
    }

    @Test
    void handoffsKeepTheirLocalTimeAcrossClockChanges() {
        List<Shift> spring = ScheduleResolver.layer(daily("09:00", "2026-03-06", 1, 2), NEW_YORK,
                at(NEW_YORK, "2026-03-07T09:00"), at(NEW_YORK, "2026-03-09T09:00"));
        assertEquals(2, spring.size());
        assertEquals(Duration.ofHours(23), Duration.between(spring.getFirst().start(), spring.getFirst().end()));
        spring.forEach(s -> assertEquals(LocalTime.of(9, 0), s.start().atZone(NEW_YORK).toLocalTime()));

        List<Shift> autumn = ScheduleResolver.layer(daily("09:00", "2026-10-30", 1, 2), NEW_YORK,
                at(NEW_YORK, "2026-10-31T09:00"), at(NEW_YORK, "2026-11-01T09:00"));
        assertEquals(Duration.ofHours(25), Duration.between(autumn.getFirst().start(), autumn.getFirst().end()));

        List<Shift> skipped = ScheduleResolver.layer(daily("02:30", "2026-03-07", 1, 2), NEW_YORK,
                at(NEW_YORK, "2026-03-07T02:30"), at(NEW_YORK, "2026-03-09T02:30"));
        assertEquals(2, skipped.size());
        assertEquals(Duration.ofHours(23), Duration.between(skipped.getFirst().start(), skipped.getFirst().end()));
        assertEquals(LocalTime.of(2, 30), skipped.get(1).end().atZone(NEW_YORK).toLocalTime());
    }

    @Test
    void aStartInsideAGapMovesNoLaterHandoff() {
        Instant from = at(NEW_YORK, "2026-06-10T00:00");
        List<Shift> shifts = ScheduleResolver.layer(daily("02:30", "2026-03-08", 1, 2, 3), NEW_YORK, from, from.plus(Duration.ofDays(5)));
        assertFalse(shifts.isEmpty());
        shifts.stream().skip(1).forEach(s -> assertEquals(LocalTime.of(2, 30), s.start().atZone(NEW_YORK).toLocalTime()));

        ZoneId havana = ZoneId.of("America/Havana");
        Instant june = at(havana, "2026-06-01T00:00");
        List<Shift> weeks = ScheduleResolver.layer(layer("weekly", "00:00", 1, 0, "2026-03-08", List.of(1, 2)), havana, june,
                june.plus(Duration.ofDays(28)));
        assertFalse(weeks.isEmpty());
        weeks.stream().skip(1).forEach(s -> assertEquals(DayOfWeek.MONDAY, s.start().atZone(havana).getDayOfWeek()));
    }

    @Test
    void restrictionsCutShifts() {
        assertEquals(List.of("1 2026-06-01T09:00..2026-06-01T17:00", "2 2026-06-02T09:00..2026-06-02T17:00"),
                resolve(layer("daily", "09:00", 0, 0, "2026-06-01", List.of(1, 2), hours("09:00", "17:00")),
                        "2026-06-01T00:00", "2026-06-03T00:00"));
        assertEquals(List.of("1 2026-06-01T00:00..2026-06-01T06:00", "1 2026-06-01T22:00..2026-06-02T06:00",
                "1 2026-06-02T22:00..2026-06-03T00:00"),
                resolve(layer("daily", "22:00", 0, 0, "2026-06-01", List.of(1), hours("22:00", "06:00")),
                        "2026-06-01T00:00", "2026-06-03T00:00"));
        // Friday 17:00 to Monday 09:00.
        assertEquals(List.of("4 2026-06-01T00:00..2026-06-01T09:00", "4 2026-06-05T17:00..2026-06-08T09:00"),
                resolve(weekly(4, new Restriction("weekly", "17:00", "09:00", 5, 1)), "2026-06-01T00:00", "2026-06-09T00:00"));
        // The morning belongs to the period that began the day before.
        assertEquals(List.of("2 2026-06-01T09:00..2026-06-01T12:00", "1 2026-06-01T12:00..2026-06-01T17:00"),
                resolve(layer("daily", "12:00", 0, 0, "2026-06-01", List.of(1, 2), hours("09:00", "17:00")),
                        "2026-06-01T00:00", "2026-06-02T00:00"));
    }

    @Test
    void aWindowInsideAGapIsLostForThatDayOnly() {
        List<Shift> days = ScheduleResolver.layer(layer("daily", "00:00", 0, 0, "2026-03-01", List.of(1), hours("01:30", "02:00")),
                NEW_YORK, at(NEW_YORK, "2026-03-07T00:00"), at(NEW_YORK, "2026-03-09T12:00"));
        assertEquals(List.of(at(NEW_YORK, "2026-03-07T01:30"), at(NEW_YORK, "2026-03-09T01:30")), days.stream().map(Shift::start).toList());
        assertEquals(List.of(at(NEW_YORK, "2026-03-07T02:00"), at(NEW_YORK, "2026-03-09T02:00")), days.stream().map(Shift::end).toList());
        assertEquals(4, ScheduleResolver.layer(layer("weekly", "09:00", 1, 0, "2026-02-01", List.of(4),
                new Restriction("weekly", "01:30", "02:30", 7, 7)), NEW_YORK, utc("2026-03-01T00:00"), utc("2026-04-01T00:00")).size());
    }

    private static final ScheduleDefinition STACK = new ScheduleDefinition(1, List.of(weekly(1), weekly(2, hours("09:00", "17:00"))));
    private static final ScheduleDefinition BASE = new ScheduleDefinition(1, List.of(weekly(1)));

    private static OncallOverride override(int id, int user, String from, String to) {
        return new OncallOverride(id, 0, user, utc(from), utc(to), null, utc("2026-05-29T00:00").plus(Duration.ofDays(id)));
    }

    private static List<String> range(ScheduleDefinition def, List<OncallOverride> overrides, String from, String to) {
        return text(ScheduleResolver.range(def, UTC, overrides, utc(from), utc(to)));
    }

    @Test
    void laterLayersWinAndOverridesTrumpAll() {
        assertEquals(List.of("2 2026-06-01T09:00..2026-06-01T17:00", "1 2026-06-01T17:00..2026-06-02T09:00"),
                range(STACK, List.of(), "2026-06-01T09:00", "2026-06-02T09:00"));
        assertEquals(List.of("1 2026-06-01T09:00..2026-06-01T12:00", "9 2026-06-01T12:00..2026-06-01T14:00",
                "1 2026-06-01T14:00..2026-06-01T17:00"),
                range(BASE, List.of(override(1, 9, "2026-06-01T12:00", "2026-06-01T14:00")), "2026-06-01T09:00", "2026-06-01T17:00"));
        assertEquals(List.of("1 2026-06-01T09:00..2026-06-01T10:00", "8 2026-06-01T10:00..2026-06-01T12:00",
                "9 2026-06-01T12:00..2026-06-01T14:00", "8 2026-06-01T14:00..2026-06-01T16:00", "1 2026-06-01T16:00..2026-06-01T17:00"),
                range(BASE, List.of(override(1, 8, "2026-06-01T10:00", "2026-06-01T16:00"),
                        override(2, 9, "2026-06-01T12:00", "2026-06-01T14:00")), "2026-06-01T09:00", "2026-06-01T17:00"));
    }

    @Test
    void exactlyOnePersonIsOnCall() {
        List<OncallOverride> day = List.of(override(1, 9, "2026-06-01T00:00", "2026-06-02T00:00"));
        assertEquals(Optional.of(9), ScheduleResolver.at(STACK, UTC, day, utc("2026-06-01T10:00")));
        assertEquals(Optional.of(2), ScheduleResolver.at(STACK, UTC, List.of(), utc("2026-06-01T10:00")));
        assertEquals(Optional.of(1), ScheduleResolver.at(STACK, UTC, List.of(), utc("2026-06-01T20:00")));
        assertEquals(Optional.empty(), ScheduleResolver.at(new ScheduleDefinition(1, List.of()), UTC, List.of(), utc("2026-06-01T00:00")));
        var now = ScheduleResolver.currentAndNext(new ScheduleDefinition(1, List.of(daily("09:00", "2026-06-01", 1, 2))), UTC,
                List.of(), utc("2026-06-01T12:00"));
        assertEquals(1, now.current().userId());
        assertEquals(2, now.next().userId());
        assertEquals(utc("2026-06-02T09:00"), now.next().start());
    }

    @Test
    void refusesUnusableDefinitions() throws Exception {
        String valid = "\"name\":\"A\",\"rotationType\":\"daily\",\"handoffTime\":\"09:00\",\"rotationStart\":\"2026-06-01\",\"userIds\":[1]";
        for (String layer : List.of(
                valid.replace("\"name\":\"A\",", ""), valid.replace("daily", "hourly"), valid.replace("09:00", "9am"),
                valid.replace("2026-06-01", "June 1"), valid.replace("[1]", "[]"), valid.replace("[1]", "[1,1]"),
                valid.replace("daily", "weekly"), valid.replace("daily", "custom"),
                valid + ",\"restrictions\":[{\"type\":\"monthly\",\"startTime\":\"09:00\",\"endTime\":\"17:00\"}]",
                valid + ",\"restrictions\":[{\"type\":\"weekly\",\"startDay\":0,\"endDay\":5,\"startTime\":\"09:00\",\"endTime\":\"17:00\"}]")) {
            assertThrows(InvalidException.class, () -> Definitions.schedule(new RawJson("{\"layers\":[{" + layer + "}]}")), layer);
        }
        assertThrows(InvalidException.class, () -> Definitions.schedule(new RawJson("{")));
        assertThrows(InvalidException.class, () -> Definitions.schedule(new RawJson("{\"schemaVersion\": 99}")));
        ScheduleDefinition def = Definitions.schedule(new RawJson("{\"layers\":[{" + valid + "}]}"));
        assertTrue(def.layers().getFirst().id().startsWith("l_"));
        assertEquals(1, def.schemaVersion());
    }
}
