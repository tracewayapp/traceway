package com.tracewayapp.traceway.services.symbolication.cache;

import com.tracewayapp.traceway.storage.ObjectStore;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ArtifactCacheTest {
    private static final long MEBIBYTE = 1 << 20;

    @TempDir
    Path directory;

    private final AtomicInteger loads = new AtomicInteger();

    private ArtifactCache cache(boolean onDisk, long maxBytes) throws IOException {
        return onDisk ? ArtifactCache.onDisk(directory, maxBytes, data -> data.hasRemaining() && data.get(0) != '!')
                : ArtifactCache.inMemory(100, maxBytes, data -> true);
    }

    private String get(ArtifactCache cache, String key, String loaded) throws IOException {
        try (Arena arena = Arena.ofConfined()) {
            ByteBuffer found = cache.get(key, arena, () -> {
                loads.incrementAndGet();
                return loaded.getBytes(StandardCharsets.UTF_8);
            });
            return StandardCharsets.UTF_8.decode(found.duplicate()).toString();
        }
    }

    private static void fail(ArtifactCache cache, IOException e) {
        try (Arena arena = Arena.ofConfined()) {
            assertEquals(e, assertThrows(IOException.class, () -> cache.get("k.tw", arena, () -> {
                throw e;
            })));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void loadsOnce(boolean onDisk) throws Exception {
        ArtifactCache cache = cache(onDisk, MEBIBYTE);
        assertEquals("hello", get(cache, "a/k.tw", "hello"));
        assertEquals("hello", get(cache, "a/k.tw", "other"));
        assertEquals(1, loads.get());
        CacheStats stats = cache.stats();
        assertEquals(List.of(1L, 1L, 1L, 5L), List.of((long) stats.entries(), stats.hits(), stats.misses(), stats.bytes()));
        assertEquals(onDisk, stats.onDisk());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void manyThreadsShareOneLoad(boolean onDisk) throws Exception {
        ArtifactCache cache = cache(onDisk, MEBIBYTE);
        CountDownLatch release = new CountDownLatch(1);
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Byte>> results = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
                results.add(threads.submit(() -> {
                    try (Arena arena = Arena.ofConfined()) {
                        return cache.get("k.tw", arena, () -> {
                            loads.incrementAndGet();
                            try {
                                release.await();
                            } catch (InterruptedException e) {
                                throw new IOException(e);
                            }
                            return new byte[] {7};
                        }).get(0);
                    }
                }));
            }
            release.countDown();
            for (Future<Byte> result : results) {
                assertEquals((byte) 7, result.get());
            }
        }
        assertEquals(1, loads.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aFailureIsRememberedUntilALoadWorks(boolean onDisk) throws Exception {
        ArtifactCache cache = cache(onDisk, MEBIBYTE);
        fail(cache, new IOException("boom"));
        assertTrue(cache.isNegative("k.tw"));
        get(cache, "k.tw", "v");
        assertFalse(cache.isNegative("k.tw"));
        cache.invalidate("k.tw");
        get(cache, "k.tw", "v");
        assertEquals(2, loads.get());
        assertEquals(0, cache.stats().negativeEntries());
    }

    @Test
    void aBrokenLoaderIsAFailure() throws Exception {
        ArtifactCache cache = cache(false, MEBIBYTE);
        try (Arena arena = Arena.ofConfined()) {
            assertThrows(IOException.class, () -> cache.get("k.tw", arena, () -> {
                throw new IllegalStateException("bug");
            }));
        }
        assertEquals(1, cache.stats().failures());
        assertEquals("v", get(cache, "k.tw", "v"));
    }

    @Test
    void waitsLongerAfterEveryFailure() {
        AtomicLong now = new AtomicLong();
        ArtifactCache cache = new ArtifactCache(new MemoryStore(10, 100), data -> true, now::get);
        for (int minutes : new int[] {1, 2, 4, 8, 15, 15}) {
            fail(cache, new ObjectStore.NotFoundException());
            now.addAndGet(Duration.ofMinutes(minutes).toNanos());
            assertTrue(cache.isNegative("k.tw"));
            now.incrementAndGet();
            assertFalse(cache.isNegative("k.tw"));
        }
        assertEquals(6, cache.stats().notFound());
        assertEquals(6, cache.stats().negativeHits());
        cache.invalidate("k.tw");
        fail(cache, new IOException("store down"));
        now.addAndGet(Duration.ofSeconds(15).toNanos() + 1);
        assertFalse(cache.isNegative("k.tw"));
    }

    @Test
    void remembersALimitedNumberOfFailures() {
        NegativeEntries negative = new NegativeEntries(System::nanoTime);
        for (int i = 0; i < 10_100; i++) {
            negative.add("k" + i, true);
        }
        assertEquals(10_000, negative.size());
        assertTrue(negative.contains("k10099"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void dropsWhatWasNotUsedForTheLongestTime(boolean onDisk) throws Exception {
        ArtifactCache cache = cache(onDisk, 10);
        get(cache, "a.tw", "aaaa");
        get(cache, "b.tw", "bbbb");
        get(cache, "a.tw", "");
        get(cache, "c.tw", "cccc");
        assertEquals(8, cache.stats().bytes());
        assertEquals(1, cache.stats().evictions());
        assertEquals("aaaa", get(cache, "a.tw", "reloaded"));
        assertEquals("new", get(cache, "b.tw", "new"));
    }

    @Test
    void whatIsTooLargeIsStillReturned() throws Exception {
        assertEquals("larger than that", get(cache(false, 3), "a.tw", "larger than that"));
        ArtifactCache one = ArtifactCache.inMemory(1, 100, data -> true);
        get(one, "a.tw", "a");
        get(one, "b.tw", "b");
        assertEquals(1, one.stats().entries());
    }

    @Test
    void filesOutlastTheProcess() throws Exception {
        get(cache(true, MEBIBYTE), "a/k.tw", "persisted");
        assertEquals("persisted", get(cache(true, MEBIBYTE), "a/k.tw", "other"));
        assertEquals(1, loads.get());
    }

    @Test
    void theOldestFilesGoFirstAtTheNextStart() throws Exception {
        ArtifactCache before = cache(true, MEBIBYTE);
        get(before, "new.tw", "1234");
        get(before, "old.tw", "1234");
        Files.setLastModifiedTime(directory.resolve("old.tw"), FileTime.from(Instant.now().minusSeconds(3600)));
        Files.writeString(directory.resolve("other.txt"), "not ours");
        assertEquals(1, cache(true, 6).stats().entries());
        assertTrue(Files.exists(directory.resolve("new.tw")));
        assertFalse(Files.exists(directory.resolve("old.tw")));
        assertTrue(Files.exists(directory.resolve("other.txt")));
    }

    @Test
    void replacesADamagedFile() throws Exception {
        Files.writeString(directory.resolve("k.tw"), "!garbage");
        assertEquals("good", get(cache(true, MEBIBYTE), "k.tw", "good"));
        assertEquals("good", Files.readString(directory.resolve("k.tw")));
        Files.writeString(directory.resolve("k.tw"), "");
        assertEquals("again", get(cache(true, MEBIBYTE), "k.tw", "again"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"../k.tw", "/k.tw", "a/../../k.tw", "a/\0.tw"})
    void neverLeavesItsDirectory(String key) throws Exception {
        ArtifactCache cache = cache(true, MEBIBYTE);
        assertEquals("twcache: cache name escapes the cache directory",
                assertThrows(IOException.class, () -> get(cache, key, "v")).getMessage());
        cache.invalidate(key);
    }

    @Test
    void startsWithADirectoryItCannotRead() throws Exception {
        Path locked = Files.createDirectory(directory.resolve("locked"));
        assertTrue(locked.toFile().setReadable(false) && locked.toFile().setExecutable(false));
        try {
            assertEquals(0, cache(true, MEBIBYTE).stats().entries());
        } finally {
            assertTrue(locked.toFile().setExecutable(true) && locked.toFile().setReadable(true));
        }
    }
}
