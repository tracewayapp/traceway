package com.tracewayapp.traceway.queries.api;

import com.tracewayapp.traceway.queries.QueryError;
import com.tracewayapp.traceway.queries.template.GoMoment;
import com.tracewayapp.traceway.queries.template.TimeLayout;
import com.tracewayapp.traceway.queries.text.GoDuration;
import com.tracewayapp.traceway.queries.text.GoFloat;
import com.tracewayapp.traceway.queries.text.GoStrings;
import java.time.Duration;
import java.time.Instant;

/** Reads the times and durations of the Prometheus and Loki APIs. What they cannot read is a {@link QueryError}. */
final class Parameters {
    private static final String RFC3339 = "2006-01-02T15:04:05.999999999Z07:00";
    /** Times further away are read as this one, about 292 million years from now: its milliseconds still fit a long. */
    private static final double MAX_SECONDS = 9.2e15;

    private Parameters() {}

    private static QueryError invalidTime(String value) {
        return QueryError.badData("cannot parse " + GoStrings.quote(value) + " to a valid timestamp");
    }

    private static Instant rfc3339(String value) {
        GoMoment moment = TimeLayout.parse(RFC3339, value, GoMoment.UTC);
        if (moment == null) {
            throw invalidTime(value);
        }
        return Instant.ofEpochSecond(moment.seconds(), moment.nanos());
    }

    /** Seconds since 1970, read to the millisecond, or RFC 3339. */
    static Instant prometheusTime(String value) {
        Double seconds = GoFloat.tryParse(value);
        if (seconds == null) {
            return rfc3339(value);
        }
        if (seconds.isNaN() || seconds.isInfinite()) {
            throw invalidTime(value);
        }
        // Go converts what an int64 cannot hold to the smallest one.
        double bounded = seconds >= 0x1p63 ? -MAX_SECONDS : Math.clamp(seconds, -MAX_SECONDS, MAX_SECONDS);
        long whole = (long) bounded;
        // Halves round away from zero.
        double millis = Math.copySign(Math.floor(Math.abs((bounded - whole) * 1e3) + 0.5), bounded);
        return Instant.ofEpochSecond(whole).plusMillis((long) millis);
    }

    /** Seconds or a PromQL duration such as 1h30m. */
    static Duration duration(String value) {
        Double seconds = GoFloat.tryParse(value);
        if (seconds != null) {
            double nanos = seconds * 1e9;
            if (Double.isNaN(nanos) || nanos >= 0x1p63 || nanos <= -0x1p63) {
                throw QueryError.badData("cannot parse " + GoStrings.quote(value) + " to a valid duration: it overflows int64");
            }
            return Duration.ofNanos((long) nanos);
        }
        try {
            return Duration.ofNanos(GoDuration.parsePrometheus(value));
        } catch (GoDuration.InvalidException e) {
            throw QueryError.badData("cannot parse " + GoStrings.quote(value) + " to a valid duration");
        }
    }

    /** Nanoseconds since 1970, seconds when there are ten digits or fewer or a fraction, or RFC 3339. */
    static Instant lokiTime(String value) {
        int point = value.indexOf('.');
        Long number = GoStrings.tryParseLong(value);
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
            throw QueryError.badData("timestamp " + GoStrings.quote(value) + " outside nanosecond range");
        }
        return time;
    }

    private static Instant fractionalSeconds(String value, int point) {
        Long seconds = GoStrings.tryParseLong(value.substring(0, point));
        String fraction = value.substring(point + 1);
        if (seconds == null || !fraction.matches("[0-9]{1,9}")) {
            throw QueryError.badData("invalid fractional seconds " + GoStrings.quote(value));
        }
        long nanos = Long.parseLong(fraction + "0".repeat(9 - fraction.length()));
        long bounded = Math.clamp(seconds, (long) -MAX_SECONDS, (long) MAX_SECONDS);
        return Instant.ofEpochSecond(bounded, value.startsWith("-") ? -nanos : nanos);
    }

    /** Whether the time is a number of nanoseconds since 1970, from 1677 to 2262. */
    static boolean fitsNanos(Instant time) {
        return !time.isBefore(Instant.EPOCH.plusNanos(Long.MIN_VALUE)) && !time.isAfter(Instant.EPOCH.plusNanos(Long.MAX_VALUE));
    }
}
