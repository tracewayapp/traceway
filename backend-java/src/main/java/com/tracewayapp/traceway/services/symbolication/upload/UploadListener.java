package com.tracewayapp.traceway.services.symbolication.upload;

import java.util.List;
import java.util.UUID;

/**
 * Told about every symbol file an upload stored, so the symbolicator drops what it had cached or built from the file it
 * replaces. The default does nothing.
 */
public interface UploadListener {
    /** @param name what a map or bundle was stored under: its file name, or an alias with its debug id */
    default void sourceMapStored(UUID projectId, String name) {}

    /**
     * One upload stored these names, whose artifacts are worth building again ahead of the first lookup. Must return at
     * once.
     */
    default void sourceMapsUploaded(UUID projectId, List<String> names) {}

    /** @param key the one of {@link SymbolKeys#androidMapping} */
    default void androidMappingStored(String key) {}

    /** @param key the one of {@link SymbolKeys#dartSymbols} */
    default void dartSymbolsStored(String key) {}

    /** @param key the one of {@link SymbolKeys#iosSymbols} */
    default void iosSymbolsStored(String key) {}
}
