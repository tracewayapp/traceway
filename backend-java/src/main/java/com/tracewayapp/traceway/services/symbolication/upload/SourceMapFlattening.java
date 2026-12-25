package com.tracewayapp.traceway.services.symbolication.upload;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.repositories.transactional.SourceMapRepository;
import com.tracewayapp.traceway.repositories.transactional.SourceMapRepository.StoredMap;
import com.tracewayapp.traceway.storage.ObjectStore;
import com.tracewayapp.traceway.util.FileNames;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Copies source maps stored per app version to where they are looked for now, once per project ({@code
 * sourcemapbackfill}). A project that fails is tried again at the next start.
 */
@Service
public class SourceMapFlattening {
    /** So that a store that hangs does not hold up the projects behind it. */
    private static final Duration TIME_PER_FILE = Duration.ofSeconds(15);

    private final Db db;
    private final UploadListener uploadListener;
    private final SourceMapRepository maps;
    private final ObjectStore store;

    SourceMapFlattening(Db db, UploadListener uploadListener, SourceMapRepository maps, ObjectStore store) {
        this.db = db;
        this.uploadListener = uploadListener;
        this.maps = maps;
        this.store = store;
    }

    /** Runs in the background until it is done or the thread is interrupted. */
    public Thread start() {
        return Thread.ofVirtual().name("source-map-flatten").start(this::run);
    }

    void run() {
        try {
            int migrated = 0;
            for (UUID projectId : db.transaction(maps::versionedProjects)) {
                if (Thread.interrupted()) {
                    return;
                }
                migrated += migrate(projectId) ? 1 : 0;
            }
            if (migrated > 0) {
                Log.info("source map flatten: migrated %d project(s) to versionless layout", migrated);
            }
        } catch (RuntimeException e) {
            Log.error("source map flatten: failed to list un-migrated projects", e);
        }
    }

    private boolean migrate(UUID projectId) {
        try {
            List<StoredMap> files = db.transaction(() -> maps.newestFiles(projectId));
            Set<String> seen = new HashSet<>();
            for (StoredMap file : files) {
                String name = FileNames.base(file.fileName());
                String key = SymbolKeys.sourceMap(projectId, name);
                if (seen.add(name) && !key.equals(file.storageKey())) {
                    copyUnlessThere(store.within(TIME_PER_FILE), file.storageKey(), key);
                    uploadListener.sourceMapStored(projectId, name);
                }
            }
            db.transaction(() -> {
                maps.markFlattened(projectId, Instant.now());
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
