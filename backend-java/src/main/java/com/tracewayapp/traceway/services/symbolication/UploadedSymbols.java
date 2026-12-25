package com.tracewayapp.traceway.services.symbolication;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.services.symbolication.cache.ArtifactCache;
import com.tracewayapp.traceway.services.symbolication.cache.CacheStats;
import com.tracewayapp.traceway.services.symbolication.upload.SymbolKeys;
import com.tracewayapp.traceway.services.symbolication.upload.UploadListener;
import com.tracewayapp.traceway.storage.ObjectStore;
import com.tracewayapp.traceway.symbolicator.Symbolicator;
import com.tracewayapp.traceway.symbolicator.android.AndroidTrace;
import com.tracewayapp.traceway.symbolicator.android.R8Artifact;
import com.tracewayapp.traceway.symbolicator.dart.DartSymbols;
import com.tracewayapp.traceway.symbolicator.dart.DartTrace;
import com.tracewayapp.traceway.symbolicator.ios.IosSymbols;
import com.tracewayapp.traceway.symbolicator.ios.IosTrace;
import com.tracewayapp.traceway.util.Strings;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

/** Resolves stack traces with the source maps and symbol files the projects uploaded. */
public final class UploadedSymbols implements Symbolicator, UploadListener {
    private final ArtifactCache cache;
    private final SymbolFiles files;
    private final SourceMapWarmup warmup;
    /** Whether built R8 artifacts are kept in the object store, which only instances with a disk cache do. */
    private final boolean storesMappings;

    private UploadedSymbols(ArtifactCache cache, boolean storesMappings, Supplier<ObjectStore> store) {
        this.cache = cache;
        this.storesMappings = storesMappings;
        files = new SymbolFiles(store);
        warmup = new SourceMapWarmup(cache, files);
    }

    public static UploadedSymbols cachedInMemory(int maxEntries, long maxBytes, Supplier<ObjectStore> store) {
        return new UploadedSymbols(ArtifactCache.inMemory(maxEntries, maxBytes, ArtifactKind::isAny), false, store);
    }

    public static UploadedSymbols cachedOnDisk(Path directory, long maxBytes, Supplier<ObjectStore> store) throws IOException {
        return new UploadedSymbols(ArtifactCache.onDisk(directory, maxBytes, ArtifactKind::isAny), true, store);
    }

    /** Finishes nothing: what was not built ahead is built on the first lookup. */
    public void stop() {
        warmup.stop();
    }

    // ---- resolving ------------------------------------------------------------------------------------------

    private String resolve(String trace, Function<TraceArtifacts, String> resolver) {
        try (TraceArtifacts artifacts = new TraceArtifacts(cache)) {
            String resolved = resolver.apply(artifacts);
            return resolved.isEmpty() ? trace : resolved;
        } catch (RuntimeException | StackOverflowError e) {
            Log.error("failed to resolve a stack trace", e);
            return trace;
        }
    }

    @Override
    public String resolveJs(Project project, String stackTrace, Map<String, String> debugIds) {
        return resolve(stackTrace, artifacts -> JsTrace.resolve(project.id(), stackTrace, debugIds, artifacts, files));
    }

    @Override
    public String resolveDart(Project project, String stackTrace) {
        return resolve(stackTrace, artifacts -> DartTrace.parse(stackTrace)
                .map(trace -> trace.render(stackTrace, dartSymbols(project.id(), trace, artifacts).orElse(null)))
                .orElse(stackTrace));
    }

    private Optional<ByteBuffer> dartSymbols(UUID projectId, DartTrace trace, TraceArtifacts artifacts) {
        if (trace.buildId().isEmpty() || trace.arch().isEmpty()) {
            return Optional.empty();
        }
        String key = SymbolKeys.dartSymbols(projectId, trace.buildId(), trace.arch());
        return find(ArtifactKind.DART, key, artifacts, () -> {
            byte[] elf = files.read(key);
            try {
                return DartSymbols.build(elf);
            } catch (IOException e) {
                throw new IOException("failed to build dart flat artifact (key=" + key + "): " + e.getMessage(), e);
            }
        });
    }

    @Override
    public String resolveIos(Project project, String stackTrace) {
        return resolve(stackTrace, artifacts -> IosTrace.parse(stackTrace)
                .map(trace -> trace.render(stackTrace,
                        uuid -> iosSymbols(project.id(), uuid, trace.arch(), artifacts).orElse(null)))
                .orElse(stackTrace));
    }

    private Optional<ByteBuffer> iosSymbols(UUID projectId, String uuid, String arch, TraceArtifacts artifacts) {
        String key = SymbolKeys.iosSymbols(projectId, uuid);
        return find(ArtifactKind.IOS, key, artifacts, () -> {
            byte[] dsym = files.read(key);
            try {
                return IosSymbols.build(dsym, uuid, arch);
            } catch (IOException e) {
                throw new IOException("failed to build ios flat artifact (key=" + key + "): " + e.getMessage(), e);
            }
        });
    }

    @Override
    public String resolveAndroid(Project project, String stackTrace, String proguardUuid) {
        if (proguardUuid.isEmpty() || !AndroidTrace.isOne(stackTrace)) {
            return stackTrace;
        }
        String key = SymbolKeys.androidMapping(project.id(), proguardUuid);
        SymbolFiles.Builder builder = () -> R8Artifact.build(files.read(key));
        return resolve(stackTrace, artifacts ->
                (storesMappings ? find(ArtifactKind.ANDROID, key, artifacts, builder)
                        : artifacts.find(SymbolKeys.artifact(key), builder::build))
                        .map(mapping -> Strings.trimRight(AndroidTrace.retrace(mapping, stackTrace), '\n'))
                        .filter(resolved -> !resolved.equals(Strings.trimRight(stackTrace, '\n')))
                        .orElse(stackTrace));
    }

    private Optional<ByteBuffer> find(ArtifactKind kind, String uploaded, TraceArtifacts artifacts, SymbolFiles.Builder builder) {
        String key = SymbolKeys.artifact(uploaded);
        return artifacts.find(key, () -> files.artifact(kind, key, builder));
    }

    // ---- uploads --------------------------------------------------------------------------------------------

    @Override
    public void sourceMapStored(UUID projectId, String name) {
        cache.invalidate(SourceMapFiles.ofUpload(projectId, name).artifact());
    }

    @Override
    public void sourceMapsUploaded(UUID projectId, List<String> names) {
        warmup.uploaded(projectId, names);
    }

    @Override
    public void androidMappingStored(String key) {
        dropArtifact(key);
    }

    @Override
    public void dartSymbolsStored(String key) {
        dropArtifact(key);
    }

    @Override
    public void iosSymbolsStored(String key) {
        dropArtifact(key);
    }

    private void dropArtifact(String uploaded) {
        String key = SymbolKeys.artifact(uploaded);
        cache.invalidate(key);
        try {
            files.delete(key);
        } catch (IOException e) {
            Log.error("failed to delete stale symbol artifact (key=" + key + ")", e);
        }
    }

    // ---- state ----------------------------------------------------------------------------------------------

    /**
     * @param storeHits source map artifacts found in the object store
     * @param builds source map artifacts built
     */
    public record Stats(CacheStats cache, long storeHits, long builds, int warmupBacklog, long warmupDropped) {}

    public Stats stats() {
        return new Stats(cache.stats(), files.storedSourceMaps(), files.builtSourceMaps(), warmup.backlog(), warmup.dropped());
    }
}
