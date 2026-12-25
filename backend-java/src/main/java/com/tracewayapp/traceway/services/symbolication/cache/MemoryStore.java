package com.tracewayapp.traceway.services.symbolication.cache;

import java.lang.foreign.Arena;
import java.nio.ByteBuffer;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

final class MemoryStore implements ArtifactStore {
    private final int maxEntries;
    private final long maxBytes;
    private final Map<String, byte[]> artifacts = new LinkedHashMap<>(16, 0.75f, true);
    private long bytes;
    private long evictions;

    MemoryStore(int maxEntries, long maxBytes) {
        this.maxEntries = maxEntries;
        this.maxBytes = maxBytes;
    }

    @Override
    public synchronized Optional<ByteBuffer> get(String key, Arena arena) {
        return Optional.ofNullable(artifacts.get(key)).map(artifact -> ByteBuffer.wrap(artifact).asReadOnlyBuffer());
    }

    @Override
    public synchronized void put(String key, byte[] artifact) {
        remove(key);
        artifacts.put(key, artifact);
        bytes += artifact.length;
        Iterator<byte[]> oldest = artifacts.values().iterator();
        while (oldest.hasNext() && (artifacts.size() > maxEntries || bytes > maxBytes)) {
            bytes -= oldest.next().length;
            oldest.remove();
            evictions++;
        }
    }

    @Override
    public synchronized void remove(String key) {
        byte[] removed = artifacts.remove(key);
        bytes -= removed == null ? 0 : removed.length;
    }

    @Override
    public synchronized Usage usage() {
        return new Usage(artifacts.size(), bytes, evictions, false);
    }
}
