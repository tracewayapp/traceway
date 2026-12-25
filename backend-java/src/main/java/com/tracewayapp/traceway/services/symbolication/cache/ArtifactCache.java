package com.tracewayapp.traceway.services.symbolication.cache;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.storage.ObjectStore;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * The lookup artifacts in use, in memory or on the local disk ({@code twcache}). Threads that miss the same key wait for
 * one load. A key that cannot be loaded is not tried again for a while, which the caller asks with {@link #isNegative}.
 */
public final class ArtifactCache {
    private static final long REPORT_INTERVAL_NANOS = Duration.ofMinutes(1).toNanos();

    /** Reads or builds an artifact. */
    @FunctionalInterface
    public interface Loader {
        byte[] load() throws IOException;
    }

    private final ArtifactStore store;
    private final Predicate<ByteBuffer> valid;
    private final LongSupplier clock;
    private final NegativeEntries negative;
    private final Map<String, CompletableFuture<byte[]>> loading = new HashMap<>();
    private final AtomicLong hits = new AtomicLong();
    private final AtomicLong misses = new AtomicLong();
    private final AtomicLong failures = new AtomicLong();
    private final AtomicLong notFound = new AtomicLong();
    private volatile double lastLoadMillis;

    private long unreported;
    private long reportedAt;

    ArtifactCache(ArtifactStore store, Predicate<ByteBuffer> valid, LongSupplier clock) {
        this.store = store;
        this.valid = valid;
        this.clock = clock;
        negative = new NegativeEntries(clock);
        reportedAt = clock.getAsLong() - REPORT_INTERVAL_NANOS;
    }

    /** @param valid whether a stored artifact can be used; one that cannot is loaded again */
    public static ArtifactCache inMemory(int maxEntries, long maxBytes, Predicate<ByteBuffer> valid) {
        return new ArtifactCache(new MemoryStore(maxEntries, maxBytes), valid, System::nanoTime);
    }

    /** @param valid whether a stored artifact can be used; one that cannot is loaded again */
    public static ArtifactCache onDisk(Path directory, long maxBytes, Predicate<ByteBuffer> valid) throws IOException {
        return new ArtifactCache(new DiskStore(directory, maxBytes), valid, System::nanoTime);
    }

    /** @param arena what the result may live in; it must not be read after this is closed */
    public ByteBuffer get(String key, Arena arena, Loader loader) throws IOException {
        Optional<ByteBuffer> stored = store.get(key, arena);
        if (stored.isPresent()) {
            if (valid.test(stored.get())) {
                hits.incrementAndGet();
                return stored.get();
            }
            store.remove(key);
        }
        CompletableFuture<byte[]> load = new CompletableFuture<>();
        CompletableFuture<byte[]> other;
        synchronized (loading) {
            other = loading.get(key);
            if (other == null) {
                stored = store.get(key, arena);
                if (stored.isPresent()) {
                    hits.incrementAndGet();
                    return stored.get();
                }
                loading.put(key, load);
            }
        }
        if (other != null) {
            byte[] artifact = join(other);
            hits.incrementAndGet();
            return view(artifact);
        }
        misses.incrementAndGet();
        return view(load(key, loader, load));
    }

    private static ByteBuffer view(byte[] artifact) {
        return ByteBuffer.wrap(artifact).asReadOnlyBuffer();
    }

    private static byte[] join(CompletableFuture<byte[]> load) throws IOException {
        try {
            return load.join();
        } catch (CompletionException e) {
            throw new IOException(e.getCause().getMessage(), e.getCause());
        }
    }

    private byte[] load(String key, Loader loader, CompletableFuture<byte[]> result) throws IOException {
        try {
            long start = System.nanoTime();
            byte[] artifact = loader.load();
            double millis = (System.nanoTime() - start) / 1000 / 1000.0;
            store.put(key, artifact);
            lastLoadMillis = millis;
            negative.remove(key);
            finish(key);
            result.complete(artifact);
            return artifact;
        } catch (IOException e) {
            throw failed(key, result, e);
        } catch (RuntimeException | StackOverflowError | OutOfMemoryError e) {
            // An uploaded file must not be able to fail an ingest, whatever it does to a parser.
            throw failed(key, result, new IOException("symbolication artifact load panicked (key=" + key + "): " + e, e));
        }
    }

    private void finish(String key) {
        synchronized (loading) {
            loading.remove(key);
        }
    }

    private IOException failed(String key, CompletableFuture<byte[]> result, IOException e) {
        boolean missing = e instanceof ObjectStore.NotFoundException;
        (missing ? notFound : failures).incrementAndGet();
        negative.add(key, missing);
        finish(key);
        result.completeExceptionally(e);
        if (!missing) {
            report(e);
        }
        return e;
    }

    /** At most once a minute, so that one broken file does not flood the log. */
    private void report(IOException e) {
        long count;
        synchronized (this) {
            unreported++;
            if (clock.getAsLong() - reportedAt < REPORT_INTERVAL_NANOS) {
                return;
            }
            reportedAt = clock.getAsLong();
            count = unreported;
            unreported = 0;
        }
        Log.error("symbolication artifact loads failed " + count + " time(s) since last report", e);
    }

    /** Whether the key failed to load a short while ago. */
    public boolean isNegative(String key) {
        return negative.contains(key);
    }

    /** Forgets the artifact, and that it could not be loaded. */
    public void invalidate(String key) {
        negative.remove(key);
        store.remove(key);
    }

    public CacheStats stats() {
        ArtifactStore.Usage usage = store.usage();
        return new CacheStats(usage.entries(), usage.bytes(), usage.evictions(), usage.onDisk(), hits.get(), misses.get(),
                failures.get(), notFound.get(), negative.hits(), negative.size(), lastLoadMillis);
    }
}
