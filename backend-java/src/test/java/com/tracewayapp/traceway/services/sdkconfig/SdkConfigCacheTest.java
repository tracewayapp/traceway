package com.tracewayapp.traceway.services.sdkconfig;

import com.tracewayapp.traceway.services.sdkconfig.document.RuleSet;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SdkConfigCacheTest {
    private final UUID project = UUID.randomUUID();

    @Test
    void anOlderLoadCannotOverwriteAnInvalidation() throws Exception {
        RuleSet old = new RuleSet(List.of(), List.of());
        RuleSet fresh = new RuleSet(List.of(), List.of());
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger loads = new AtomicInteger();
        SdkConfigCache cache = new SdkConfigCache(null, id -> {
            if (loads.incrementAndGet() > 1) {
                return fresh;
            }
            started.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            return old;
        }, Clock.systemUTC());

        CompletableFuture<RuleSet> slow = CompletableFuture.supplyAsync(() -> cache.get(project));
        started.await();
        cache.invalidate(project);
        assertSame(fresh, cache.get(project));
        release.countDown();
        assertSame(old, slow.get());
        assertSame(fresh, cache.get(project));
        assertEquals(2, loads.get());
    }

    @Test
    void aFailedLoadIsTriedAgain() {
        AtomicInteger loads = new AtomicInteger();
        SdkConfigCache cache = new SdkConfigCache(null, id -> {
            if (loads.incrementAndGet() == 1) {
                throw new IllegalStateException("database is locked");
            }
            return new RuleSet(List.of(), List.of());
        }, Clock.systemUTC());
        assertThrows(IllegalStateException.class, () -> cache.get(project));
        cache.get(project);
        cache.get(project);
        assertEquals(2, loads.get());
    }
}
