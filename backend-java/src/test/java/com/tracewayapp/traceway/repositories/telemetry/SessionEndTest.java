package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.Session;
import com.tracewayapp.traceway.models.telemetry.SessionRecording;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The scenarios of {@code shared/session_activity_test.go}; times are minutes after the start. */
class SessionEndTest {
    private static final Instant START = Instant.parse("2026-09-26T12:00:00Z");
    private static final double LATE = 18 * 60;

    private static Instant at(Number minutes) {
        return minutes == null ? null : START.plusNanos(length(minutes));
    }

    private static long length(Number minutes) {
        return (long) (minutes.doubleValue() * Duration.ofMinutes(1).toNanos());
    }

    private static Session session(Number end, Number minutes) {
        return new Session(null, new UUID(0, 1), new UUID(0, 2), START, at(end), length(minutes), "", Map.of(), "", "", "", false,
                null);
    }

    private static Arguments row(String name, Number end, Number stored, Number last, Number inSpan, Number received, Number now,
            Number wantEnd, Number wantLength, boolean recorded) {
        return Arguments.of(name, end, stored, last, inSpan, received, now, wantEnd, wantLength, recorded);
    }

    static Stream<Arguments> ends() {
        return Stream.of(
                row("no segments keeps the stored end", 3, 0, null, null, null, 60, 3, 0, false),
                row("no segments and no end stays open", null, 0, null, null, null, 60, null, 0, false),
                row("an idle session ends at its last activity", null, 0, 4, null, null, 30, 4, 4, true),
                row("recent activity is in progress", null, 0, 20, null, null, 25, null, 20, true),
                row("idle is measured on the server's clock", null, 0, 4, null, 20, 30, null, 4, true),
                row("a close shortly after activity is kept", 5, 0, 4, null, null, 6, 5, 5, true),
                row("a late timer's end falls back to activity", 125, 0, 10, null, null, 130, 10, 10, true),
                row("activity after the end reopens", 20, 0, 50, null, null, 55, null, 50, true),
                row("activity before the start clamps to zero", null, 0, -2, null, null, 30, 0, 0, true),
                row("an end in the second before the last segment closes", 5, 0, 5.01, null, null, 6, 5.01, 5.01, true),
                row("the end is measured from the clamped activity", 14, 0, -2, null, null, 30, 14, 14, true),
                row("segments after the close keep it", 60, 0, LATE, 59.5, null, LATE + 1, 60, 60, true),
                row("a close past the cap falls back to it", 70, 0, LATE, 64, null, LATE + 1, 65, 65, true),
                row("past the cap a session is over", null, 0, 300, 40, null, 301, 40, 40, true),
                row("a tab idle after seconds ends there", null, 0, LATE, 0.125, null, LATE + 1, 0.125, 0.125, true),
                row("segments only past the cap record nothing", null, 0, 300, null, null, 301, 0, 0, true),
                row("an end past the cap is capped", 70, 0, 64, null, null, 71, 65, 65, true),
                row("the same without segments", LATE, LATE, null, null, null, LATE + 1, 65, 65, false),
                row("a client clock behind keeps a live session open", null, 0, 29, null, 129, 130, null, 29, true));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("ends")
    void resolves(String name, Number end, Number stored, Number last, Number inSpan, Number received, Number now, Number wantEnd,
            Number wantLength, boolean recorded) {
        Session resolved = SessionEnd.resolve(session(end, stored), new SessionEnd.Activity(at(last), at(inSpan), at(received)),
                at(now));
        assertEquals(at(wantEnd), resolved.endedAt());
        assertEquals(length(wantLength), resolved.duration());
        assertEquals(recorded, resolved.hasRecording());
    }

    static Stream<Arguments> cutoffs() {
        return Stream.of(Arguments.of("no segments", 20, null, null, 65), Arguments.of("activity inside the cap", 20, 30, null, 65),
                Arguments.of("the SDK's close", 60, 600, 59, 60), Arguments.of("the last activity inside", null, 600, 12, 12));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cutoffs")
    void cutsOff(String name, Number end, Number last, Number inSpan, Number want) {
        assertEquals(at(want), SessionEnd.resolve(session(end, 0), new SessionEnd.Activity(at(last), at(inSpan), null), at(601))
                .cutoffAt());
    }

    private static SessionRecording segment(UUID session, int index, String file, Instant recorded, Instant ended) {
        return new SessionRecording(UUID.randomUUID(), new UUID(0, 1), null, session, index, file, recorded, ended);
    }

    @Test
    void dropsSegmentsPastTheCutoff() {
        List<SessionRecording> segments = List.of(segment(null, 0, "", at(1), at(1)), segment(null, 1, "", at(66), at(65)),
                segment(null, 2, "", at(64), null), segment(null, 3, "", at(70), at(70)), segment(null, 4, "", at(900), null));
        assertEquals(List.of(0, 1, 2), SessionEnd.segmentsUntil(segments, START.plus(SessionEnd.MAX_SPAN)).stream()
                .map(SessionRecording::segmentIndex).toList());
    }

    static Stream<Arguments> clips() {
        UUID session = new UUID(0, 7);
        UUID other = new UUID(0, 8);
        Instant before = START.minusSeconds(60);
        return Stream.of(
                Arguments.of("no rows", List.of(), List.of()),
                Arguments.of("clips of their own: the newest", List.of(segment(null, 0, "new", START, null),
                        segment(null, 0, "old", before, null)), List.of("new")),
                Arguments.of("segments in index order", List.of(segment(session, 5, "s/5", START, null),
                        segment(session, 4, "s/4", START, null), segment(session, 10, "s/10", START, null)),
                        List.of("s/4", "s/5", "s/10")),
                Arguments.of("an upload repeated is one file", List.of(segment(session, 5, "s/5", START, null),
                        segment(session, 4, "s/4", START, null), segment(session, 4, "s/4", before, null),
                        segment(session, 5, "s/5", before, null)), List.of("s/4", "s/5")),
                Arguments.of("the same index in two sessions", List.of(segment(other, 4, "b/4", START, null),
                        segment(session, 4, "a/4", START, null)), List.of("a/4", "b/4")),
                Arguments.of("a clip follows the segments", List.of(segment(null, 0, "clip", START, null),
                        segment(session, 5, "s/5", START, null), segment(null, 0, "older", before, null),
                        segment(session, 4, "s/4", before, null)), List.of("s/4", "s/5", "clip")));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("clips")
    void picksTheFilesOfAnException(String name, List<SessionRecording> newestFirst, List<String> files) {
        assertEquals(files, ExceptionRecording.segments(newestFirst).stream().map(SessionRecording::filePath).toList());
    }
}
