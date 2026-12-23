package com.tracewayapp.traceway.symbolication.upload;

import com.tracewayapp.traceway.db.Repositories;
import org.jdbi.v3.core.Handle;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** The table source maps were listed in while they were stored per app version; only {@link SourceMapFlattening} reads it. */
public interface SourceMapRepository {
    record StoredMap(String fileName, String storageKey) {}

    static SourceMapRepository get() {
        return Repositories.get(SourceMapRepository.class);
    }

    /** The projects whose source maps still have to be moved. */
    List<UUID> versionedProjects(Handle tx);

    /** The last upload of every file. */
    List<StoredMap> newestFiles(Handle tx, UUID projectId);

    void markFlattened(Handle tx, UUID projectId, Instant at);
}
