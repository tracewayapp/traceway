package com.tracewayapp.traceway.services.symbolication;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.storage.ObjectStore;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/** The uploaded symbol files and the artifacts built from them, both in the object store. */
final class SymbolFiles {
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(5);

    /** Makes an artifact from the uploaded files. */
    @FunctionalInterface
    interface Builder {
        byte[] build() throws IOException;
    }

    private final Supplier<ObjectStore> store;
    private final AtomicLong storedSourceMaps = new AtomicLong();
    private final AtomicLong builtSourceMaps = new AtomicLong();

    /** @param store asked on every use, since a later install replaces it */
    SymbolFiles(Supplier<ObjectStore> store) {
        this.store = store;
    }

    /** The time is limited, because an ingest request waits for the file. */
    byte[] read(String key) throws IOException {
        FutureTask<byte[]> read = new FutureTask<>(() -> store.get().read(key));
        Thread.ofVirtual().name("symbol-file-read").start(read);
        try {
            return read.get(READ_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IOException failure) {
                throw failure;
            }
            throw new IOException(e.getCause().getMessage(), e.getCause());
        } catch (TimeoutException e) {
            read.cancel(true);
            throw new IOException("reading " + key + " took longer than " + READ_TIMEOUT.toSeconds() + "s", e);
        } catch (InterruptedException e) {
            read.cancel(true);
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("interrupted while reading " + key);
        }
    }

    /** The stored artifact, or a new one, which is then stored. */
    byte[] artifact(ArtifactKind kind, String key, Builder builder) throws IOException {
        boolean replace = true;
        try {
            byte[] stored = read(key);
            if (kind.isValid(ByteBuffer.wrap(stored))) {
                count(kind, storedSourceMaps);
                return stored;
            }
        } catch (ObjectStore.NotFoundException e) {
            // Not built yet.
        } catch (IOException e) {
            // For source maps a store that fails is not written to; the artifact there may be fine.
            replace = kind != ArtifactKind.SOURCE_MAP;
            Log.error(kind.readFailure + " (key=" + key + ")", e);
        }
        byte[] built = builder.build();
        count(kind, builtSourceMaps);
        if (replace) {
            try {
                store.get().write(key, built);
            } catch (IOException | RuntimeException e) {
                Log.error(kind.writeFailure + " (key=" + key + ")", e);
            }
        }
        return built;
    }

    private static void count(ArtifactKind kind, AtomicLong total) {
        if (kind == ArtifactKind.SOURCE_MAP) {
            total.incrementAndGet();
        }
    }

    void delete(String key) throws IOException {
        store.get().delete(key);
    }

    /** Source map artifacts that were found in the store. */
    long storedSourceMaps() {
        return storedSourceMaps.get();
    }

    long builtSourceMaps() {
        return builtSourceMaps.get();
    }
}
