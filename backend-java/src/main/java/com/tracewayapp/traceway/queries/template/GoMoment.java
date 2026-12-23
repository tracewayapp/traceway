package com.tracewayapp.traceway.queries.template;

import com.tracewayapp.traceway.util.GoTime;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/** Go's {@code time.Time}: an instant and the location it is shown in. */
public record GoMoment(long seconds, int nanos, Location location) {
    public static final Location UTC = new Location("UTC", ZoneOffset.UTC, "UTC");
    public static final Location LOCAL = new Location("Local", ZoneId.systemDefault(), null);
    /** Year 1 in UTC, the zero {@code time.Time}. */
    public static final GoMoment ZERO = new GoMoment(-62_135_596_800L, 0, UTC);

    private static final long NANOS = 1_000_000_000L;
    private static final DateTimeFormatter ABBREVIATION = DateTimeFormatter.ofPattern("zzz", Locale.US);

    /** @param abbreviation of a zone with a fixed offset, null when it depends on the time */
    public record Location(String name, ZoneId zone, String abbreviation) {
        /** Null for an unknown name. */
        public static Location load(String name) {
            ZoneId zone = GoTime.loadLocation(name);
            if (zone == null) {
                return null;
            }
            return zone == ZoneOffset.UTC ? UTC : new Location(name, zone, null);
        }

        static Location fixed(String abbreviation, int offsetSeconds) {
            return new Location(abbreviation, ZoneOffset.ofTotalSeconds(offsetSeconds), abbreviation);
        }

        /** The offset of a zone abbreviation of this location, null when it has none of that name. */
        Integer offsetOf(String wanted, long epochSeconds) {
            long halfYear = 182 * 86_400L;
            for (long at : new long[] {epochSeconds, epochSeconds - halfYear, epochSeconds + halfYear}) {
                GoMoment moment = new GoMoment(at, 0, this);
                if (moment.abbreviation().equals(wanted)) {
                    return moment.offset();
                }
            }
            return null;
        }

        int offsetAt(long epochSeconds) {
            return zone.getRules().getOffset(Instant.ofEpochSecond(epochSeconds)).getTotalSeconds();
        }

        @Override
        public String toString() {
            return name;
        }
    }

    public static GoMoment of(Instant instant) {
        return new GoMoment(instant.getEpochSecond(), instant.getNano(), UTC);
    }

    public static GoMoment ofNanos(long nanos) {
        return new GoMoment(Math.floorDiv(nanos, NANOS), (int) Math.floorMod(nanos, NANOS), UTC);
    }

    public GoMoment in(Location location) {
        return new GoMoment(seconds, nanos, location);
    }

    Instant instant() {
        return Instant.ofEpochSecond(seconds, nanos);
    }

    int offset() {
        return location.offsetAt(seconds);
    }

    OffsetDateTime dateTime() {
        return instant().atOffset(ZoneOffset.ofTotalSeconds(offset()));
    }

    /** Empty when the location was made of a bare offset. */
    String abbreviation() {
        return location.abbreviation != null ? location.abbreviation : ABBREVIATION.format(instant().atZone(location.zone));
    }

    public long unixNano() {
        return seconds * NANOS + nanos;
    }

    public long unixMilli() {
        return seconds * 1000 + nanos / 1_000_000;
    }

    public long unixMicro() {
        return seconds * 1_000_000 + nanos / 1000;
    }

    GoMoment plusNanos(long duration) {
        Instant sum = instant().plusNanos(duration);
        return new GoMoment(sum.getEpochSecond(), sum.getNano(), location);
    }

    /** {@code Time.AddDate}: out of range months and days carry over. */
    GoMoment plusDate(long years, long months, long days) {
        LocalDateTime local = dateTime().toLocalDateTime();
        LocalDateTime month = local.withDayOfMonth(1).plusYears(years).plusMonths(months);
        return at(month.plusDays(local.getDayOfMonth() - 1 + days), location);
    }

    /** {@code time.Date}: a time the clocks skipped is read with the offset from before the change. */
    static GoMoment at(LocalDateTime local, Location location) {
        long wall = local.toEpochSecond(ZoneOffset.UTC);
        int offset = location.offsetAt(wall);
        if (offset != 0) {
            // The offset was looked up as if the wall clock were UTC; near a change the right one is that of the instant.
            offset = location.offsetAt(wall - offset);
        }
        return new GoMoment(wall - offset, local.getNano(), location);
    }

    /** {@code Time.Sub}, which stays within the range of a duration. */
    long minus(GoMoment other) {
        try {
            return Math.addExact(Math.multiplyExact(Math.subtractExact(seconds, other.seconds), NANOS), (long) nanos - other.nanos);
        } catch (ArithmeticException e) {
            return seconds < other.seconds ? Long.MIN_VALUE : Long.MAX_VALUE;
        }
    }

    int compare(GoMoment other) {
        int c = Long.compare(seconds, other.seconds);
        return c != 0 ? c : Integer.compare(nanos, other.nanos);
    }

    @Override
    public String toString() {
        return TimeLayout.format(this, "2006-01-02 15:04:05.999999999 -0700 MST");
    }
}
