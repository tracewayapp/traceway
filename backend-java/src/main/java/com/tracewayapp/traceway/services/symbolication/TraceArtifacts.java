package com.tracewayapp.traceway.services.symbolication;

import com.tracewayapp.traceway.services.symbolication.cache.ArtifactCache;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/** The artifacts one stack trace needs. Each is taken from the cache once and stays readable until this is closed. */
final class TraceArtifacts implements AutoCloseable {
    private final ArtifactCache cache;
    private final Arena arena = Arena.ofConfined();
    private final Map<String, Optional<ByteBuffer>> artifacts = new HashMap<>();

    TraceArtifacts(ArtifactCache cache) {
        this.cache = cache;
    }

    /** @return empty when there is none, or when it could not be loaded, which the cache reports */
    Optional<ByteBuffer> find(String key, ArtifactCache.Loader loader) {
        if (cache.isNegative(key)) {
            return Optional.empty();
        }
        return artifacts.computeIfAbsent(key, missing -> {
            try {
                return Optional.of(cache.get(key, arena, loader));
            } catch (IOException e) {
                return Optional.empty();
            }
        });
    }

    @Override
    public void close() {
        arena.close();
    }
}
