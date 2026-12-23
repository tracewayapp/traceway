package com.tracewayapp.traceway.telemetry.read;

import com.tracewayapp.traceway.telemetry.model.SessionRecording;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/** Which stored files make up the recording of an exception ({@code shared.ExceptionRecordingSegments}). */
public final class ExceptionRecording {
    private ExceptionRecording() {}

    static final int ROW_LIMIT = 2000;

    /**
     * The browser SDK uploads a clip as the segments of the session in its lookback window, each tagged with the
     * exception: those are every stored file in segment order, an upload repeated counting once. A clip stored without a
     * session is one file per exception, the newest; it was recorded last, so it follows the session's segments.
     */
    public static List<SessionRecording> segments(List<SessionRecording> newestFirst) {
        Set<String> seen = new HashSet<>();
        Stream<SessionRecording> segments = newestFirst.stream()
                .filter(row -> row.sessionId() != null && seen.add(row.filePath()))
                .sorted(Comparator.comparingInt(SessionRecording::segmentIndex).thenComparing(SessionRecording::filePath));
        Optional<SessionRecording> clip = newestFirst.stream().filter(row -> row.sessionId() == null).findFirst();
        return Stream.concat(segments, clip.stream()).toList();
    }
}
