package com.tracewayapp.traceway.services.symbolication;

import com.tracewayapp.traceway.services.symbolication.cache.ArtifactCache;
import com.tracewayapp.traceway.services.symbolication.upload.DebugIds;
import com.tracewayapp.traceway.services.symbolication.upload.SymbolKeys;
import com.tracewayapp.traceway.storage.ObjectStore;
import com.tracewayapp.traceway.symbolicator.sourcemap.SourceMapArtifact;
import com.tracewayapp.traceway.util.FileNames;
import java.io.IOException;
import java.util.UUID;

/**
 * Where a bundle, its source map and their artifact are.
 *
 * @param bundle the key of the bundle
 */
record SourceMapFiles(String bundle) {
    private static final String MAP = ".map";

    /** @param name a file name without directories, or an alias of {@link DebugIds} */
    static SourceMapFiles of(UUID projectId, String name) {
        return new SourceMapFiles(SymbolKeys.sourceMap(projectId, name));
    }

    /** @param name the bundle or the map, as uploaded or as an alias of {@link DebugIds} */
    static SourceMapFiles ofUpload(UUID projectId, String name) {
        String file = name.startsWith(DebugIds.DIRECTORY) ? name : FileNames.base(name);
        return of(projectId, file.endsWith(MAP) ? file.substring(0, file.length() - MAP.length()) : file);
    }

    String map() {
        return bundle + MAP;
    }

    String artifact() {
        return SymbolKeys.artifact(map());
    }

    ArtifactCache.Loader loader(SymbolFiles files) {
        return () -> files.artifact(ArtifactKind.SOURCE_MAP, artifact(), () -> {
            byte[] map = files.read(map());
            byte[] code;
            try {
                code = files.read(bundle);
            } catch (ObjectStore.NotFoundException e) {
                code = new byte[0];
            } catch (IOException e) {
                throw new IOException("failed to read bundle (key=" + bundle + "): " + e.getMessage(), e);
            }
            return SourceMapArtifact.build(map, code);
        });
    }
}
