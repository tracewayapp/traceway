package com.tracewayapp.traceway.monitoring;

import com.tracewayapp.traceway.monitoring.LogVolume.Counts;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LogVolumeTest {
    /** Go's TestLogVolumeWindowAndIdleZero. */
    @Test
    void onlyTheLastHalfMinuteCounts() {
        LogVolume volume = new LogVolume();
        volume.add(100, new Counts(10, 8, 2, 1, 1));
        volume.add(129, new Counts(5, 5, 0, 0, 0));
        assertEquals(new Counts(15, 13, 2, 1, 1), volume.lastHalfMinute(129));
        assertEquals(new Counts(5, 5, 0, 0, 0), volume.lastHalfMinute(130));
        assertEquals(Counts.NONE, volume.lastHalfMinute(159));
        volume.add(160, new Counts(1, 1, 0, 0, 0));
        assertEquals(new Counts(1, 1, 0, 0, 0), volume.lastHalfMinute(160));
    }
}
