package com.tracewayapp.traceway.services.symbolication.upload;

import com.tracewayapp.traceway.storage.LocalStore;
import com.tracewayapp.traceway.storage.ObjectStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/** A store in a directory that counts its writes and can be slow or fail. */
final class ObservedStore implements ObjectStore {
    final AtomicInteger writes = new AtomicInteger();
    final AtomicInteger peak = new AtomicInteger();
    /** Writes of keys that end like this fail; null for none. */
    volatile String failing;
    final List<Duration> limits = new CopyOnWriteArrayList<>();
    private final AtomicInteger running = new AtomicInteger();
    private final LocalStore files;
    private final int delayMillis;

    ObservedStore(Path directory, int delayMillis) throws IOException {
        this.files = new LocalStore(directory.toString());
        this.delayMillis = delayMillis;
    }

    @Override
    public void write(String key, byte[] data) throws IOException {
        writes.incrementAndGet();
        peak.accumulateAndGet(running.incrementAndGet(), Math::max);
        try {
            Thread.sleep(delayMillis);
            if (failing != null && key.endsWith(failing)) {
                throw new IOException("synthetic storage failure");
            }
            files.write(key, data);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        } finally {
            running.decrementAndGet();
        }
    }

    @Override
    public byte[] read(String key) throws IOException {
        return files.read(key);
    }

    @Override
    public void delete(String key) throws IOException {
        files.delete(key);
    }

    @Override
    public ObjectStore within(Duration limit) {
        limits.add(limit);
        return this;
    }

    String text(String key) throws IOException {
        return new String(read(key), StandardCharsets.UTF_8);
    }
}
