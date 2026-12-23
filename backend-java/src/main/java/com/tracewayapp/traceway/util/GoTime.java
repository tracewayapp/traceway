package com.tracewayapp.traceway.util;

import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Set;

/** {@code time.LoadLocation}: IANA zone names, plus "", "UTC" and "Local". */
public final class GoTime {
    private GoTime() {}

    private static final Set<String> IANA = ZoneId.getAvailableZoneIds();

    /** The zone, or null when Go's time.LoadLocation would fail. */
    public static ZoneId loadLocation(String name) {
        if (name.isEmpty() || name.equals("UTC")) {
            return ZoneOffset.UTC;
        }
        if (name.equals("Local")) {
            return ZoneId.systemDefault();
        }
        if (!IANA.contains(name)) {
            return null;
        }
        return ZoneId.of(name);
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
