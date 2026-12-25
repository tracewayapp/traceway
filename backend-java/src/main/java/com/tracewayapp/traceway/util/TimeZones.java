package com.tracewayapp.traceway.util;

import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** {@code time.LoadLocation}: IANA zone names, plus "", "UTC" and "Local". */
public final class TimeZones {
    private TimeZones() {}

    /** Java also lists the {@code SystemV} zones, which the tz database dropped. */
    private static final Set<String> IANA = ZoneId.getAvailableZoneIds().stream().filter(id -> !id.startsWith("SystemV/"))
            .collect(Collectors.toUnmodifiableSet());
    /** Names of the tz database Java leaves out, with the zones they link to there. */
    private static final Map<String, String> LINKS = Map.of("EST", "America/Panama", "MST", "America/Phoenix",
            "HST", "Pacific/Honolulu", "ROC", "Asia/Taipei", "GMT+0", "Etc/GMT", "GMT-0", "Etc/GMT", "Factory", "Etc/GMT");

    /** The zone, or null when Go's time.LoadLocation would fail. */
    public static ZoneId loadLocation(String name) {
        if (name.isEmpty() || name.equals("UTC")) {
            return ZoneOffset.UTC;
        }
        if (name.equals("Local")) {
            return ZoneId.systemDefault();
        }
        String zone = LINKS.getOrDefault(name, name);
        return IANA.contains(zone) ? ZoneId.of(zone) : null;
    }

    /** {@code oncall.LoadTimezone}: the messages organization and schedule validation answer with. */
    public static String timezoneProblem(String name) {
        if (name.isEmpty()) {
            return "A timezone is required.";
        }
        if (loadLocation(name) == null) {
            return "Unknown timezone \"" + name + "\".";
        }
        return null;
    }
}
