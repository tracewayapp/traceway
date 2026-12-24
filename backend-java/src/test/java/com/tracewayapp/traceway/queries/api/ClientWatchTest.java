package com.tracewayapp.traceway.queries.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tracewayapp.traceway.queries.promql.engine.Interruption;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.Test;

class ClientWatchTest {
    private final Interruption interruption = Interruption.after(Duration.ofSeconds(30));

    private boolean waitForCancel() {
        while (!interruption.isCanceled() && !interruption.isExpired()) {
            LockSupport.parkNanos(1_000_000);
        }
        return interruption.isCanceled();
    }

    @Test
    void cancelsTheQueryOfAClientThatLeft() {
        assertTrue(ClientWatch.during(() -> true, interruption, this::waitForCancel));
    }

    /** A look after the answer would take a byte of the connection's next request. */
    @Test
    void neverLooksAfterTheQuery() throws InterruptedException {
        AtomicInteger looks = new AtomicInteger();
        assertEquals("done", ClientWatch.during(() -> looks.incrementAndGet() < 0, interruption, () -> "done"));
        int before = looks.get();
        Thread.sleep(600);
        assertEquals(before, looks.get());
        assertFalse(interruption.isCanceled());
    }
}
