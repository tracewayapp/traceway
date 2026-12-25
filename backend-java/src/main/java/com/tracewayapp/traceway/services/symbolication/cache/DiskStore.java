package com.tracewayapp.traceway.services.symbolication.cache;

import com.tracewayapp.traceway.config.Log;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileChannel.MapMode;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Artifacts as files that are mapped for a lookup, not read. They outlast the process: the modification time of a file
 * says when it was used, for the next start.
 */
final class DiskStore implements ArtifactStore {
    private static final String EXTENSION = ".tw";
    private static final Duration TOUCH_INTERVAL = Duration.ofMinutes(10);

    private record Entry(long size, Instant touchedAt) {}

    private record Found(String key, long size, FileTime usedAt) {}

    private final Path directory;
    private final long maxBytes;
    private final Map<String, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);
    private long bytes;
    private long evictions;

    DiskStore(Path directory, long maxBytes) throws IOException {
        this.directory = directory.normalize();
        this.maxBytes = maxBytes;
        try {
            Files.createDirectories(directory);
        } catch (IOException e) {
            throw new IOException("failed to create tw cache dir: " + e.getMessage(), e);
        }
        List<Found> files = find();
        files.sort(Comparator.comparing(Found::usedAt));
        for (Found file : files) {
            entries.put(file.key, new Entry(file.size, Instant.EPOCH));
            bytes += file.size;
        }
        evict();
    }

    private List<Found> find() throws IOException {
        List<Found> files = new ArrayList<>();
        Files.walkFileTree(directory, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                if (file.toString().endsWith(EXTENSION)) {
                    files.add(new Found(directory.relativize(file).toString(), attributes.size(), attributes.lastModifiedTime()));
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException e) {
                return skip(file, e);
            }

            @Override
            public FileVisitResult postVisitDirectory(Path visited, IOException e) {
                return e == null ? FileVisitResult.CONTINUE : skip(visited, e);
            }

            private FileVisitResult skip(Path path, IOException e) {
                Log.error("skipping unreadable tw cache entry (path=" + path + ")", e);
                return FileVisitResult.CONTINUE;
            }
        });
        return files;
    }

    private Path path(String key) throws IOException {
        try {
            Path path = directory.resolve(key).normalize();
            if (!key.startsWith("/") && path.startsWith(directory) && !path.equals(directory)) {
                return path;
            }
        } catch (InvalidPathException e) {
            // Refused like a key outside the directory.
        }
        throw new IOException("twcache: cache name escapes the cache directory");
    }

    @Override
    public Optional<ByteBuffer> get(String key, Arena arena) {
        ByteBuffer artifact;
        try (FileChannel file = FileChannel.open(path(key), StandardOpenOption.READ)) {
            artifact = file.map(MapMode.READ_ONLY, 0, file.size(), arena).asByteBuffer();
        } catch (IOException | UnsupportedOperationException | IndexOutOfBoundsException e) {
            return Optional.empty();
        }
        used(key, artifact.limit());
        return Optional.of(artifact);
    }

    @Override
    public void put(String key, byte[] artifact) throws IOException {
        Path path = path(key);
        Files.createDirectories(path.getParent());
        Path written = Files.createTempFile(path.getParent(), ".tw-", null);
        try {
            Files.write(written, artifact);
            Files.move(written, path, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(written);
        }
        used(key, artifact.length);
    }

    private void used(String key, long size) {
        Instant now = Instant.now();
        boolean touch;
        synchronized (this) {
            Entry before = entries.get(key);
            touch = before != null && before.touchedAt.isBefore(now.minus(TOUCH_INTERVAL));
            entries.put(key, new Entry(size, before == null || touch ? now : before.touchedAt));
            bytes += size - (before == null ? 0 : before.size);
            evict();
        }
        if (touch) {
            try {
                Files.setLastModifiedTime(path(key), FileTime.from(now));
            } catch (IOException e) {
                // Evicted since, or read-only: the file only looks older than it is at the next start.
            }
        }
    }

    private synchronized void evict() {
        Iterator<Map.Entry<String, Entry>> oldest = entries.entrySet().iterator();
        while (bytes > maxBytes && oldest.hasNext()) {
            Map.Entry<String, Entry> entry = oldest.next();
            bytes -= entry.getValue().size;
            oldest.remove();
            delete(entry.getKey());
            evictions++;
        }
    }

    @Override
    public synchronized void remove(String key) {
        Entry removed = entries.remove(key);
        bytes -= removed == null ? 0 : removed.size;
        delete(key);
    }

    private void delete(String key) {
        try {
            Files.deleteIfExists(path(key));
        } catch (IOException e) {
            // A file that stays is validated when it is read and found again at the next start.
        }
    }

    @Override
    public synchronized Usage usage() {
        return new Usage(entries.size(), bytes, evictions, true);
    }
}
