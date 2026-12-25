package com.tracewayapp.traceway.query.api;

import com.tracewayapp.traceway.query.QueryError;
import com.tracewayapp.traceway.query.template.Moment;
import com.tracewayapp.traceway.query.template.TimeLayout;
import com.tracewayapp.traceway.query.text.ByteText;
import com.tracewayapp.traceway.query.text.QueryDuration;
import com.tracewayapp.traceway.util.FloatText;
import java.time.Duration;
import java.time.Instant;

/** Reads the times and durations of the Prometheus and Loki APIs. What they cannot read is a {@link QueryError}. */
public final class Parameters {
    private static final String RFC3339 = "2006-01-02T15:04:05.999999999Z07:00";
    /** Times further away are read as this one, about 292 million years from now: its milliseconds still fit a long. */
    private static final double MAX_SECONDS = 9.2e15;

    private Parameters() {}

    private static QueryError invalidTime(String value) {
        return QueryError.badData("cannot parse " + ByteText.quote(value) + " to a valid timestamp");
    }

    private static Instant rfc3339(String value) {
        Moment moment = TimeLayout.parse(RFC3339, value, Moment.UTC);
        if (moment == null) {
            throw invalidTime(value);
        }
        return Instant.ofEpochSecond(moment.seconds(), moment.nanos());
    }

    /** Seconds since 1970, read to the millisecond, or RFC 3339. */
    public static Instant prometheusTime(String value) {
        Double seconds = FloatText.tryParse(value);
        if (seconds == null) {
            return rfc3339(value);
        }
        if (seconds.isNaN() || seconds.isInfinite()) {
            throw invalidTime(value);
        }
        // What is too large for a long wraps to the smallest one, as clients have always been answered.
        double bounded = seconds >= 0x1p63 ? -MAX_SECONDS : Math.clamp(seconds, -MAX_SECONDS, MAX_SECONDS);
        long whole = (long) bounded;
        // Halves round away from zero.
        double millis = Math.copySign(Math.floor(Math.abs((bounded - whole) * 1e3) + 0.5), bounded);
        return Instant.ofEpochSecond(whole).plusMillis((long) millis);
    }

    /** Seconds or a PromQL duration such as 1h30m. */
    public static Duration duration(String value) {
        Double seconds = FloatText.tryParse(value);
        if (seconds != null) {
            double nanos = seconds * 1e9;
            if (Double.isNaN(nanos) || nanos >= 0x1p63 || nanos <= -0x1p63) {
                throw QueryError.badData("cannot parse " + ByteText.quote(value) + " to a valid duration: it overflows int64");
            }
            return Duration.ofNanos((long) nanos);
        }
        try {
            return Duration.ofNanos(QueryDuration.parsePrometheus(value));
        } catch (QueryDuration.InvalidException e) {
            throw QueryError.badData("cannot parse " + ByteText.quote(value) + " to a valid duration");
        }
    }

    /** Refuses a step that no range can be divided into. */
    public static void requireStep(Duration step) {
        if (!step.isPositive()) {
            throw QueryError.badData("zero or negative query resolution step widths are not accepted. Try a positive integer");
        }
        if (step.compareTo(Duration.ofMillis(1)) < 0) {
            throw QueryError.badData("the query resolution step must be at least 1ms");
        }
    }

    /** Nanoseconds since 1970, seconds when there are ten digits or fewer or a fraction, or RFC 3339. */
    public static Instant lokiTime(String value) {
        int point = value.indexOf('.');
        Long number = ByteText.tryParseLong(value);
        Instant time;
        if (point >= 0 && value.indexOf('T') < 0) {
            time = fractionalSeconds(value, point);
        } else if (number != null) {
            boolean isSeconds = value.replaceFirst("^[+-]+", "").length() <= 10;
            time = isSeconds ? Instant.ofEpochSecond(number) : Instant.EPOCH.plusNanos(number);
        } else {
            time = rfc3339(value);
        }
        if (!fitsNanos(time)) {
            throw QueryError.badData("timestamp " + ByteText.quote(value) + " outside nanosecond range");
        }
        return time;
    }

    private static Instant fractionalSeconds(String value, int point) {
        Long seconds = ByteText.tryParseLong(value.substring(0, point));
        String fraction = value.substring(point + 1);
        if (seconds == null || !fraction.matches("[0-9]{1,9}")) {
            throw QueryError.badData("invalid fractional seconds " + ByteText.quote(value));
        }
        long nanos = Long.parseLong(fraction + "0".repeat(9 - fraction.length()));
        long bounded = Math.clamp(seconds, (long) -MAX_SECONDS, (long) MAX_SECONDS);
        return Instant.ofEpochSecond(bounded, value.startsWith("-") ? -nanos : nanos);
    }

    /** Whether the time is a number of nanoseconds since 1970, from 1677 to 2262. */
    public static boolean fitsNanos(Instant time) {
        return !time.isBefore(Instant.EPOCH.plusNanos(Long.MIN_VALUE)) && !time.isAfter(Instant.EPOCH.plusNanos(Long.MAX_VALUE));
    }
}
