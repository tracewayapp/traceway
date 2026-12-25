package com.tracewayapp.traceway.services.symbolication.cache;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.nio.ByteBuffer;
import java.util.Optional;

/** Where {@link ArtifactCache} keeps artifacts; what was not used for the longest time makes room for new ones. */
sealed interface ArtifactStore permits MemoryStore, DiskStore {
    /** @param arena what is read from a file stays readable until it is closed */
    Optional<ByteBuffer> get(String key, Arena arena);

    void put(String key, byte[] artifact) throws IOException;

    void remove(String key);

    Usage usage();

    record Usage(int entries, long bytes, long evictions, boolean onDisk) {}
}
