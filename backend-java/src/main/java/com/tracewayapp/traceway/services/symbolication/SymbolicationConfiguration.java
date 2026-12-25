package com.tracewayapp.traceway.services.symbolication;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.SymbolSettings;
import com.tracewayapp.traceway.storage.ObjectStore;
import com.tracewayapp.traceway.util.Quoting;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Set;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The symbolicator, with its cache in memory or on disk. */
@Configuration(proxyBeanMethods = false)
class SymbolicationConfiguration {
    /** What finds the functions of a JavaScript bundle; the name is the one Go has for it. */
    private static final String PARSER = "scan";
    /** The parser that the scan replaced, which existing settings still name. */
    private static final String FORMER_PARSER = "goja";

    @Bean(destroyMethod = "stop")
    UploadedSymbols uploadedSymbols(Config config, ObjectStore objectStore) {
        SymbolSettings settings = config.symbols();
        if (!Set.of("", PARSER, FORMER_PARSER).contains(settings.parser())) {
            throw new IllegalStateException("symbolicator parser init failed: scopes: unknown bundle parser "
                    + Quoting.quote(settings.parser()) + " (available: " + PARSER + ")");
        }
        return switch (settings.cache()) {
            case "memory" -> UploadedSymbols.cachedInMemory(settings.maxEntries(), settings.maxBytes(), () -> objectStore);
            case "disk" -> {
                try {
                    yield UploadedSymbols.cachedOnDisk(Path.of(settings.diskPath()), settings.maxDiskBytes(), () -> objectStore);
                } catch (IOException e) {
                    throw new IllegalStateException(
                            "source map disk cache init failed: symbolicator disk cache: " + e.getMessage(), e);
                }
            }
            default -> throw new IllegalStateException("unknown SOURCEMAP_CACHE_TYPE: " + settings.cache());
        };
    }
}
