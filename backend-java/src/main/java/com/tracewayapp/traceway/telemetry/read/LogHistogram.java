package com.tracewayapp.traceway.telemetry.read;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;

/** The volume strip over the log table: how many logs of each level per time bucket. */
public final class LogHistogram {
    private LogHistogram() {}

    /** A body search over more than this reads too much without another filter. The 24h preset ends on a full minute. */
    public static final Duration UNSCOPED_BODY_SEARCH = Duration.ofHours(24).plusMinutes(5);

    private static final int DEFAULT_BUCKETS = 80;
    private static final int MIN_BUCKETS = 10;
    private static final int MAX_BUCKETS = 200;
    private static final long DAY = 86400;
    private static final long[] STEPS = {1, 2, 5, 10, 15, 30, 60, 120, 300, 600, 900, 1800, 3600, 7200, 10800, 21600, 43200, DAY,
            2 * DAY, 7 * DAY};

    /**
     * The level of a log as the severity badge labels it: by the severity text when that names one, otherwise by the
     * OpenTelemetry severity number. 0 is unknown, 1 trace, 6 fatal.
     */
    static final String LEVEL = """
            CASE
                WHEN UPPER(severity_text) IN ('FATAL', 'CRITICAL') THEN 6
                WHEN UPPER(severity_text) = 'ERROR' THEN 5
                WHEN UPPER(severity_text) IN ('WARN', 'WARNING') THEN 4
                WHEN UPPER(severity_text) = 'INFO' THEN 3
                WHEN UPPER(severity_text) = 'DEBUG' THEN 2
                WHEN UPPER(severity_text) = 'TRACE' THEN 1
                WHEN severity_number >= 21 THEN 6
                WHEN severity_number >= 17 THEN 5
                WHEN severity_number >= 13 THEN 4
                WHEN severity_number >= 9 THEN 3
                WHEN severity_number >= 5 THEN 2
                WHEN severity_number >= 1 THEN 1
                ELSE 0
            END""";

    /** @param bucket the start in Unix seconds, a multiple of the step */
    public record Counted(long bucket, int level, long count) {}

    public record Bucket(Instant start, long fatal, long error, long warn, long info, long debug, long trace, long unknown) {
        static Bucket of(long start, long[] levels) {
            return new Bucket(Instant.ofEpochSecond(start), levels[6], levels[5], levels[4], levels[3], levels[2], levels[1],
                    levels[0]);
        }

        public long total() {
            return fatal + error + warn + info + debug + trace + unknown;
        }
    }

    /** How many buckets a request may get; 0 asks for the default. */
    public static int buckets(int requested) {
        return Math.clamp(requested == 0 ? DEFAULT_BUCKETS : requested, MIN_BUCKETS, MAX_BUCKETS);
    }

    private static long count(Instant from, Instant to, long step) {
        return Math.floorDiv(to.getEpochSecond(), step) - Math.floorDiv(from.getEpochSecond(), step) + 1;
    }

    /** The smallest round step, in seconds, that splits the range into at most so many buckets; whole days past the largest. */
    public static long step(Instant from, Instant to, int maxBuckets) {
        int most = Math.max(maxBuckets, 1);
        for (long step : STEPS) {
            if (count(from, to, step) <= most) {
                return step;
            }
        }
        long days = Duration.between(from, to).toSeconds() / DAY / most + 1;
        while (count(from, to, days * DAY) > most) {
            days++;
        }
        return days * DAY;
    }

    /** Every bucket of the range, empty ones included. */
    public static List<Bucket> lay(Instant from, Instant to, long step, List<Counted> counted) {
        long first = Math.floorDiv(from.getEpochSecond(), step) * step;
        long[][] levels = new long[(int) count(from, to, step)][7];
        for (Counted row : counted) {
            long index = Math.floorDiv(row.bucket() - first, step);
            if (index >= 0 && index < levels.length) {
                levels[(int) index][row.level()] += row.count();
            }
        }
        return Stream.iterate(0, i -> i < levels.length, i -> i + 1).map(i -> Bucket.of(first + i * step, levels[i])).toList();
    }
}
