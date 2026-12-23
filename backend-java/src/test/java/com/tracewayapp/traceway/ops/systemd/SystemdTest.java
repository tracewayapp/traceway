package com.tracewayapp.traceway.ops.systemd;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SystemdTest {
    private static Duration heartbeat(String usec, String pid) {
        return Systemd.heartbeat(Map.of("WATCHDOG_USEC", usec, "WATCHDOG_PID", pid)::get, 42);
    }

    /** Go's TestSystemdWatchdogInterval. */
    @ParameterizedTest
    @CsvSource(textBlock = """
            '',        '', 0
            20000000,  '', 5000
            4000000,   '', 2000
            120000000, '', 5000
            20000000,  42, 5000
            20000000,  43, 0
            """)
    void heartbeatInterval(String usec, String pid, long millis) {
        assertEquals(Duration.ofMillis(millis), heartbeat(usec, pid));
    }

    @ParameterizedTest
    @ValueSource(strings = {"invalid", "0", "-1"})
    void aBadTimeoutIsRefused(String usec) {
        assertThrows(IllegalArgumentException.class, () -> heartbeat(usec, ""));
    }

    @Test
    void heartbeatsGoOnAfterAFailure() throws Exception {
        AtomicInteger sent = new AtomicInteger();
        CountDownLatch enough = new CountDownLatch(4);
        CountDownLatch watchdog = Systemd.keepAlive(Duration.ofMillis(5), state -> {
            assertEquals("WATCHDOG=1", state);
            enough.countDown();
            if (sent.incrementAndGet() <= 2) {
                throw new IOException("expected by the test");
            }
        });
        assertTrue(enough.await(5, TimeUnit.SECONDS));
        watchdog.countDown();
    }

    @Test
    void extensionsEndWithTheBudget() throws Exception {
        List<Long> micros = new CopyOnWriteArrayList<>();
        Duration budget = Duration.ofMillis(200);
        AutoCloseable heartbeat = Systemd.extendStartup(new Systemd.Extension(Duration.ofMillis(20), Duration.ofMillis(80), budget),
                state -> micros.add(Long.parseLong(state.substring("EXTEND_TIMEOUT_USEC=".length()))));
        Thread.sleep(400);
        heartbeat.close();
        assertEquals(80_000, micros.getFirst());
        assertTrue(micros.getLast() < 80_000, micros::toString);
        assertTrue(micros.size() <= 10, micros::toString);
    }

    @Test
    void nothingIsSentAfterTheMigrations() throws Exception {
        List<String> states = new CopyOnWriteArrayList<>();
        CountDownLatch sending = new CountDownLatch(1);
        AutoCloseable heartbeat = Systemd.extendStartup(Systemd.Extension.MIGRATIONS, state -> {
            sending.countDown();
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                throw new IOException(e);
            }
            states.add(state);
        });
        assertTrue(sending.await(5, TimeUnit.SECONDS));
        heartbeat.close();
        assertEquals(List.of("EXTEND_TIMEOUT_USEC=60000000"), states);
    }
}
