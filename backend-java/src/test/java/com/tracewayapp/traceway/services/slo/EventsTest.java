package com.tracewayapp.traceway.services.slo;

import com.tracewayapp.traceway.models.slo.Events;
import com.tracewayapp.traceway.models.slo.Progress;
import com.tracewayapp.traceway.models.slo.Snapshot;
import java.time.Instant;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class EventsTest {
    private static final double TARGET = 0.999;

    @Test
    void measuresTheBudget() {
        Events window = new Events(999_500, 1_000_000);
        assertEquals(0.9995, window.sli(), 1e-6);
        assertEquals(50, window.budgetRemaining(TARGET), 1e-6);
        assertEquals(-20, new Events(998_800, 1_000_000).budgetRemaining(TARGET), 1e-6);
        assertEquals(14.4, new Events(9_856, 10_000).burnRate(TARGET), 1e-6);
        assertEquals(0, new Events(0, 0).burnRate(TARGET));
        assertNull(window.budgetRemaining(1));
    }

    @Test
    void judgesTheTarget() {
        assertEquals("no_data", new Events(0, 0).status(0.99));
        assertEquals("ok", new Events(99, 100).status(0.99));
        assertEquals("breached", new Events(98, 100).status(0.99));
    }

    @Test
    void snapshotsLeaveUnknownValuesOut() {
        Instant now = Instant.now();
        var progress = new Progress(now, now, null, null);
        Events none = new Events(0, 0);
        Snapshot empty = Snapshot.of(new Snapshot.Sums(none, none, none), 0.99, now, progress);
        assertEquals("no_data", empty.status());
        assertNull(empty.currentSli());
        assertNull(empty.budgetRemaining());
        assertNull(empty.burnRate1h());
        Snapshot full = Snapshot.of(new Snapshot.Sums(new Events(995, 1000), new Events(100, 100), new Events(90, 100)), 0.99, now,
                progress);
        assertEquals("ok", full.status());
        assertEquals(99.5, full.currentSli(), 1e-6);
        assertEquals(50, full.budgetRemaining(), 1e-6);
        assertEquals(10, full.burnRate1h(), 1e-6);
        assertEquals(0, full.burnRate6h(), 1e-6);
    }
}
