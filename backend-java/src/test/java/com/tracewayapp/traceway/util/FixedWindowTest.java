package com.tracewayapp.traceway.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class FixedWindowTest {
    @Test
    void countsEveryClientByItself() {
        FixedWindow window = new FixedWindow(2, Duration.ofMinutes(1));
        assertEquals(Duration.ZERO, window.take("a"));
        assertEquals(Duration.ZERO, window.take("a"));
        Duration wait = window.take("a");
        assertTrue(wait.toSeconds() >= 58 && wait.toSeconds() <= 60, wait::toString);
        assertEquals(Duration.ZERO, window.take("b"));
    }

    @Test
    void aWindowThatIsOverStartsAgainBeforeTheNextSweep() throws InterruptedException {
        FixedWindow window = new FixedWindow(1, Duration.ofMillis(20));
        assertEquals(Duration.ZERO, window.take("a"));
        Thread.sleep(30);
        assertEquals(Duration.ZERO, window.take("a"));
        assertTrue(window.take("a").isPositive());
    }

    @Test
    void manyClientsDoNotSlowDownACall() {
        FixedWindow window = new FixedWindow(1, Duration.ofMinutes(1));
        long started = System.nanoTime();
        for (int i = 0; i < 100_000; i++) {
            window.take("client " + i);
        }
        Duration taken = Duration.ofNanos(System.nanoTime() - started);
        assertTrue(taken.toSeconds() < 5, taken::toString);
    }
}
