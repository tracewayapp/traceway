package com.tracewayapp.traceway.ops.lifecycle;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ShutdownTest {
    private final List<String> events = new CopyOnWriteArrayList<>();

    private static Supplier<Duration> limit(Duration limit) {
        long end = System.nanoTime() + limit.toNanos();
        return () -> Duration.ofNanos(Math.max(0, end - System.nanoTime()));
    }

    private void shutdown(Duration limit, Runnable... parts) {
        new Shutdown(limit(limit), List.of(parts), () -> events.add("drain"), () -> events.add("flush"),
                left -> events.add(left.isZero() ? "close late" : "close")).run();
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void partsStopTogetherAndMonitoringEndsLast() {
        CountDownLatch other = new CountDownLatch(1);
        shutdown(Duration.ofSeconds(20), () -> await(other), other::countDown);
        assertEquals(List.of("drain", "drain", "close"), events);
    }

    @Test
    void aSlowPartGetsTheWholeLimitAndTelemetryIsExportedHalfway() {
        shutdown(Duration.ofSeconds(2), () -> {
            while (!events.contains("flush")) {
                Thread.onSpinWait();
            }
            events.add("part");
        });
        assertEquals(List.of("drain", "flush", "part", "drain", "close"), events);
    }

    @Test
    void aStuckPartDoesNotHoldUpTheEnd() {
        CountDownLatch never = new CountDownLatch(1);
        shutdown(Duration.ofMillis(100), () -> await(never));
        assertEquals(List.of("drain", "flush", "close late"), events);
        never.countDown();
    }

    @Test
    void aFailingPartDoesNotKeepTheOthersFromEnding() {
        shutdown(Duration.ofSeconds(20), () -> {
            throw new IllegalStateException("expected by the test");
        }, () -> events.add("part"));
        assertTrue(events.contains("part"));
        assertEquals("close", events.getLast());
    }

    @Test
    void onlyLibrariesUnpackedIntoTheDirectoryAreItsOwn() {
        assertEquals(List.of(Path.of("/tmp/sqlite-3-abc-libsqlitejdbc.so")), ExtractedLibraries.unpacked(List.of(
                "7f00-7f01 r-xp 00000000 08:01 1  /tmp/sqlite-3-abc-libsqlitejdbc.so",
                "7f01-7f02 r--p 00001000 08:01 1  /tmp/sqlite-3-abc-libsqlitejdbc.so",
                "7f02-7f03 r--p 00001000 08:01 2  /tmp/other/lib.so",
                "7f03-7f04 r--p 00001000 08:01 3  /usr/lib/libc.so",
                "7f04-7f05 rw-p 00000000 00:00 0  [heap]"), Path.of("/tmp")));
    }
}
