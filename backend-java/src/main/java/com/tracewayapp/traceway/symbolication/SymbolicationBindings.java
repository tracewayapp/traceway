package com.tracewayapp.traceway.symbolication;

import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.ops.health.SymbolCacheStats;
import com.tracewayapp.traceway.storage.ObjectStore;
import com.tracewayapp.traceway.symbolication.cache.CacheStats;
import com.tracewayapp.traceway.symbolication.service.SymbolFileIdentity;
import com.tracewayapp.traceway.symbolication.service.UploadedSymbols;
import com.tracewayapp.traceway.symbolication.upload.SymbolFileReader;
import com.tracewayapp.traceway.symbolication.upload.UploadListener;
import com.tracewayapp.traceway.util.GoQuote;
import dagger.Provides;
import jakarta.inject.Singleton;
import java.io.IOException;
import java.nio.file.Path;

/** What ingest, the uploads and the health reports see of the symbolicator. */
@dagger.Module
public abstract class SymbolicationBindings {
    private static final long MEBIBYTE = 1 << 20;
    /** The only parser of JavaScript bundles there is; the name is the one Go has for its own. */
    private static final String PARSER = "goja";

    private SymbolicationBindings() {}

    @Provides
    @Singleton
    static UploadedSymbols symbols(Config config, ObjectStore objectStore) {
        if (!config.symbolicatorParser.isEmpty() && !config.symbolicatorParser.equals(PARSER)) {
            throw new IllegalStateException("symbolicator parser init failed: scopes: unknown bundle parser "
                    + GoQuote.quote(config.symbolicatorParser) + " (available: " + PARSER + ")");
        }
        return open(config, objectStore);
    }

    @Provides
    static Symbolicator symbolicator(UploadedSymbols symbols) {
        return symbols;
    }

    @Provides
    static UploadListener uploadListener(UploadedSymbols symbols) {
        return symbols;
    }

    @Provides
    static SymbolFileReader symbolFileReader() {
        return new SymbolFileIdentity();
    }

    @Provides
    static SymbolCacheStats.Source cacheStats(UploadedSymbols symbols) {
        return () -> healthOf(symbols.stats());
    }

    private static SymbolCacheStats healthOf(UploadedSymbols.Stats stats) {
        CacheStats cache = stats.cache();
        return new SymbolCacheStats(cache.entries(), cache.bytes(), cache.negativeEntries(), cache.lastLoadMillis(),
                stats.warmupBacklog(), cache.hits(), cache.misses(), cache.evictions(), cache.failures(), cache.notFound(),
                cache.negativeHits(), stats.storeHits(), stats.builds(), stats.warmupDropped(), cache.onDisk());
    }

    private static UploadedSymbols open(Config config, ObjectStore objectStore) {
        return switch (config.sourceMapCacheType) {
            case "", "memory" -> UploadedSymbols.cachedInMemory(Config.positiveInt(config.sourceMapCacheMaxEntries, 200),
                    Config.positiveInt(config.sourceMapCacheMaxBytesMB, 500) * MEBIBYTE, () -> objectStore);
            case "disk" -> {
                String directory = config.sourceMapDiskCachePath.isEmpty() ? "./twcache" : config.sourceMapDiskCachePath;
                try {
                    yield UploadedSymbols.cachedOnDisk(Path.of(directory),
                            Config.positiveInt(config.sourceMapDiskCacheMaxMB, 2048) * MEBIBYTE, () -> objectStore);
                } catch (IOException e) {
                    throw new IllegalStateException(
                            "source map disk cache init failed: symbolicator disk cache: " + e.getMessage(), e);
                }
            }
            default -> throw new IllegalStateException("unknown SOURCEMAP_CACHE_TYPE: " + config.sourceMapCacheType);
        };
    }
}
