package com.tracewayapp.traceway.util;

import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class TimeZonesTest {
    private static final Instant JULY = Instant.parse("2026-07-01T00:00:00Z");

    @Test
    void takesTheNamesOfTheTzDatabase() {
        String[][] offsets = {{"EST", "-5"}, {"MST", "-7"}, {"HST", "-10"}, {"ROC", "+8"}, {"GMT+0", "+0"}, {"America/New_York", "-4"},
                {"", "+0"}};
        for (String[] o : offsets) {
            assertEquals(ZoneOffset.ofHours(Integer.parseInt(o[1])), TimeZones.loadLocation(o[0]).getRules().getOffset(JULY), o[0]);
        }
        for (String bad : new String[] {"Mars/Base", "+02:00", "UTC+2", "SystemV/EST5", "est"}) {
            assertNull(TimeZones.loadLocation(bad), bad);
        }
    }
}
