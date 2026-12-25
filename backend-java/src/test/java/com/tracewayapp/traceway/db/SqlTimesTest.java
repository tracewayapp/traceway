package com.tracewayapp.traceway.db;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Random;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SqlTimesTest {
    @Test
    void writesTheLayoutsOfTheGoServer() {
        Instant time = Instant.parse("2026-12-03T01:07:21.61377828Z");
        assertEquals("2026-12-03 01:07:21.61377828 +0000 UTC", SqlTimes.goString(time));
        assertEquals("2026-12-03T01:07:21.613778280Z", SqlTimes.fixedNano(time));
        assertEquals("2026-12-03 01:07:21 +0000 UTC", SqlTimes.goString(Instant.parse("2026-12-03T01:07:21Z")));
        assertEquals("0001-01-01T00:00:00.000000000Z", SqlTimes.fixedNano(Instant.parse("0001-01-01T00:00:00Z")));
    }

    @Test
    void readsBackWhatItWrites() {
        DateTimeFormatter library = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSSSSS'Z'").withZone(ZoneOffset.UTC);
        Random random = new Random(7);
        for (int i = 0; i < 20_000; i++) {
            Instant time = Instant.ofEpochSecond(random.nextLong(-62135596800L, 253402300800L), i % 5 == 0 ? 0 : random.nextInt(1_000_000_000));
            assertEquals(library.format(time), SqlTimes.fixedNano(time));
            assertEquals(time, SqlTimes.parse(SqlTimes.fixedNano(time)));
            assertEquals(time, SqlTimes.parse(SqlTimes.goString(time)));
        }
    }

    @Test
    void readsEveryOtherLayout() {
        Instant time = Instant.parse("2026-12-03T01:07:21Z");
        for (String text : new String[] {"2026-12-03 01:07:21", "2026-12-03T01:07:21Z", "2026-12-03T03:07:21+02:00",
            "2026-12-03 03:07:21 +0200 CEST", "2026-12-03 01:07:21+00", "2026-12-03 01:07:21 +0000 UTC m=+0.5"}) {
            assertEquals(time, SqlTimes.parse(text), text);
        }
        assertThrows(DateTimeException.class, () -> SqlTimes.parse("2026-13-03 01:07:21 +0000 UTC"));
        assertThrows(IllegalArgumentException.class, () -> SqlTimes.parse("yesterday"));
    }
}
