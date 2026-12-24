package com.tracewayapp.traceway.symbolication.upload;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.storage.ObjectStore;
import com.tracewayapp.traceway.symbolication.upload.SourceMapRepository.StoredMap;
import com.tracewayapp.traceway.util.GoPath;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Copies source maps stored per app version to where they are looked for now, once per project ({@code
 * sourcemapbackfill}). A project that fails is tried again at the next start.
 */
public final class SourceMapFlattening {
    /** So that a store that hangs does not hold up the projects behind it. */
    private static final Duration TIME_PER_FILE = Duration.ofSeconds(15);

    private final SourceMapRepository maps;
    private final ObjectStore store;

    SourceMapFlattening(SourceMapRepository maps, ObjectStore store) {
        this.maps = maps;
        this.store = store;
    }

    /** Runs in the background until it is done or the thread is interrupted. */
    public static Thread start() {
        SourceMapFlattening flattening = new SourceMapFlattening(SourceMapRepository.get(), ObjectStore.get());
        return Thread.ofVirtual().name("source-map-flatten").start(flattening::run);
    }

    void run() {
        try {
            int migrated = 0;
            for (UUID projectId : Db.transaction(maps::versionedProjects)) {
                if (Thread.interrupted()) {
                    return;
                }
                migrated += migrate(projectId) ? 1 : 0;
            }
            if (migrated > 0) {
                Log.logf("source map flatten: migrated %d project(s) to versionless layout", migrated);
            }
        } catch (RuntimeException e) {
            Log.error("source map flatten: failed to list un-migrated projects", e);
        }
    }

    private boolean migrate(UUID projectId) {
        try {
            List<StoredMap> files = Db.transaction(tx -> maps.newestFiles(tx, projectId));
            Set<String> seen = new HashSet<>();
            for (StoredMap file : files) {
                String name = GoPath.base(file.fileName());
                String key = SymbolKeys.sourceMap(projectId, name);
                if (seen.add(name) && !key.equals(file.storageKey())) {
                    copyUnlessThere(store.within(TIME_PER_FILE), file.storageKey(), key);
                    UploadListener.get().sourceMapStored(projectId, name);
                }
            }
            Db.transaction(tx -> {
                maps.markFlattened(tx, projectId, Instant.now());
                return null;
            });
            return true;
        } catch (IOException | RuntimeException e) {
            Log.error("source map flatten: failed for project " + projectId, e);
            return false;
        }
    }

    /** A file that is there already is a newer upload; one whose original is gone has nothing left to copy. */
    private static void copyUnlessThere(ObjectStore store, String from, String to) throws IOException {
        try {
            store.read(to);
        } catch (ObjectStore.NotFoundException e) {
            byte[] data;
            try {
                data = store.read(from);
            } catch (ObjectStore.NotFoundException gone) {
                return;
            }
            store.write(to, data);
        }
    }
}
