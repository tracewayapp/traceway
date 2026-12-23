package com.tracewayapp.traceway.symbolication;

import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.ops.health.SymbolCacheStats;
import com.tracewayapp.traceway.storage.ObjectStore;
import com.tracewayapp.traceway.symbolication.cache.CacheStats;
import com.tracewayapp.traceway.symbolication.service.SymbolFileIdentity;
import com.tracewayapp.traceway.symbolication.service.UploadedSymbols;
import com.tracewayapp.traceway.symbolication.upload.SymbolFileReader;
import com.tracewayapp.traceway.symbolication.upload.UploadListener;
import com.tracewayapp.traceway.util.GoQuote;

import java.io.IOException;
import java.nio.file.Path;

/** Source maps and symbol files. It has no routes of its own: ingest and the uploads call what it installs. */
public final class SymbolicationModule implements Module {
    private static final long MEBIBYTE = 1 << 20;
    /** The only parser of JavaScript bundles there is; the name is the one Go has for its own. */
    private static final String PARSER = "goja";

    private UploadedSymbols symbols;

    @Override
    public String name() {
        return "symbolication";
    }

    @Override
    public void init(App app) {
        Config config = app.config();
        symbols = open(config);
        if (!config.symbolicatorParser.isEmpty() && !config.symbolicatorParser.equals(PARSER)) {
            throw new IllegalStateException("symbolicator parser init failed: scopes: unknown bundle parser "
                    + GoQuote.quote(config.symbolicatorParser) + " (available: " + PARSER + ")");
        }
        Symbolicator.install(symbols);
        UploadListener.install(symbols);
        SymbolFileReader.install(new SymbolFileIdentity());
        Repositories.register(SymbolCacheStats.Source.class, () -> healthOf(symbols.stats()));
    }

    private static SymbolCacheStats healthOf(UploadedSymbols.Stats stats) {
        CacheStats cache = stats.cache();
        return new SymbolCacheStats(cache.entries(), cache.bytes(), cache.negativeEntries(), cache.lastLoadMillis(),
                stats.warmupBacklog(), cache.hits(), cache.misses(), cache.evictions(), cache.failures(), cache.notFound(),
                cache.negativeHits(), stats.storeHits(), stats.builds(), stats.warmupDropped(), cache.onDisk());
    }

    private static UploadedSymbols open(Config config) {
        return switch (config.sourceMapCacheType) {
            case "", "memory" -> UploadedSymbols.cachedInMemory(Config.positiveInt(config.sourceMapCacheMaxEntries, 200),
                    Config.positiveInt(config.sourceMapCacheMaxBytesMB, 500) * MEBIBYTE, ObjectStore::get);
            case "disk" -> {
                String directory = config.sourceMapDiskCachePath.isEmpty() ? "./twcache" : config.sourceMapDiskCachePath;
                try {
                    yield UploadedSymbols.cachedOnDisk(Path.of(directory),
                            Config.positiveInt(config.sourceMapDiskCacheMaxMB, 2048) * MEBIBYTE, ObjectStore::get);
                } catch (IOException e) {
                    throw new IllegalStateException(
                            "source map disk cache init failed: symbolicator disk cache: " + e.getMessage(), e);
                }
            }
            default -> throw new IllegalStateException("unknown SOURCEMAP_CACHE_TYPE: " + config.sourceMapCacheType);
        };
    }

    @Override
    public void stop(App app) {
        symbols.stop();
    }
}
