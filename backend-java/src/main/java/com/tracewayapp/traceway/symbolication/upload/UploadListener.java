package com.tracewayapp.traceway.symbolication.upload;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Told about every symbol file an upload stored, so the symbolicator drops what it had cached or built from the file it
 * replaces. The default does nothing.
 */
public interface UploadListener {
    AtomicReference<UploadListener> INSTALLED = new AtomicReference<>(new UploadListener() {});

    static UploadListener get() {
        return INSTALLED.get();
    }

    static void install(UploadListener listener) {
        INSTALLED.set(listener);
    }

    /** {@code InvalidateSourceMap}: a map or bundle was written under {@code name} (a file name or a debug id alias). */
    default void sourceMapStored(UUID projectId, String name) {}

    /**
     * {@code GenerateTWArtifactsAsync}: one upload stored these names; drop their artifacts and build new ones ahead of
     * the first lookup. Must return at once.
     */
    default void sourceMapsUploaded(UUID projectId, List<String> names) {}

    /** {@code InvalidateAndroidMapping}, with the key of {@link SymbolKeys#androidMapping}. */
    default void androidMappingStored(String key) {}

    /** {@code InvalidateDartSymbols}, with the key of {@link SymbolKeys#dartSymbols}. */
    default void dartSymbolsStored(String key) {}

    /** {@code InvalidateIOSSymbols}, with the key of {@link SymbolKeys#iosSymbols}. */
    default void iosSymbolsStored(String key) {}
}
