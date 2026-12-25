package com.tracewayapp.traceway.config;

/**
 * How source maps and symbols are read, and where parsed ones are kept.
 *
 * @param cache {@code memory} or {@code disk}
 */
public record SymbolSettings(String parser, String cache, int maxEntries, long maxBytes, String diskPath, long maxDiskBytes) {
    static SymbolSettings of(Variables env) {
        return new SymbolSettings(
                env.text("SYMBOLICATOR_PARSER"),
                env.text("SOURCEMAP_CACHE_TYPE", "memory"),
                env.number("SOURCEMAP_CACHE_MAX_ENTRIES", 1, 200),
                env.megabytes("SOURCEMAP_CACHE_MAX_BYTES_MB", 500),
                env.text("SOURCEMAP_DISK_CACHE_PATH", "./twcache"),
                env.megabytes("SOURCEMAP_DISK_CACHE_MAX_MB", 2048));
    }
}
