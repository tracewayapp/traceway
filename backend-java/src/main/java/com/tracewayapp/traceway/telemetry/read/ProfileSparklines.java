package com.tracewayapp.traceway.telemetry.read;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** The small charts of a list of profiles: a range in 16 buckets. */
final class ProfileSparklines {
    private static final int BUCKETS = 16;
    private static final Duration LONGEST = Duration.ofNanos(Long.MAX_VALUE);

    private final long seconds;
    private final long first;
    private final Map<List<String>, List<Double>> lines = new HashMap<>();

    ProfileSparklines(Window window) {
        Duration range = Duration.between(window.from(), window.to());
        this.seconds = Math.max(1, (range.compareTo(LONGEST) > 0 ? LONGEST : range).toSeconds() / BUCKETS);
        this.first = window.from().getEpochSecond() / seconds * seconds;
    }

    long bucketSeconds() {
        return seconds;
    }

    /** The line of a listed group, which stays empty until a row falls into it. */
    List<Double> of(String service, String type) {
        return lines.computeIfAbsent(List.of(service, type), key -> new ArrayList<>());
    }

    /** Leaves out what no listed group asked for. */
    void add(String service, String type, long bucket, double value) {
        List<Double> line = lines.get(List.of(service, type));
        if (line == null) {
            return;
        }
        if (line.isEmpty()) {
            line.addAll(Collections.nCopies(BUCKETS, 0.0));
        }
        int position = (int) Math.clamp((bucket - first) / seconds, 0, BUCKETS - 1);
        line.set(position, line.get(position) + value);
    }
}
