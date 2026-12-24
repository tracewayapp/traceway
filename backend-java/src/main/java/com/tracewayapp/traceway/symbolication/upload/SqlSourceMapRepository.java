package com.tracewayapp.traceway.symbolication.upload;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** The main database, SQLite or PostgreSQL. */
@Singleton
public final class SqlSourceMapRepository implements SourceMapRepository {
    @Inject
    SqlSourceMapRepository() {
}

    @Override
    public List<UUID> versionedProjects(Handle tx) {
        return tx.createQuery("SELECT DISTINCT project_id FROM source_maps WHERE project_id NOT IN "
                + "(SELECT project_id FROM source_map_flatten_migrations)").mapTo(UUID.class).list();
    }

    @Override
    public List<StoredMap> newestFiles(Handle tx, UUID projectId) {
        return tx.createQuery("SELECT s.file_name, s.storage_key FROM source_maps s JOIN (SELECT file_name, "
                        + "MAX(uploaded_at) AS mx FROM source_maps WHERE project_id = :project_id GROUP BY file_name) g "
                        + "ON s.file_name = g.file_name AND s.uploaded_at = g.mx WHERE s.project_id = :project_id")
                .bind("project_id", projectId)
                .mapTo(StoredMap.class)
                .list();
    }

    @Override
    public void markFlattened(Handle tx, UUID projectId, Instant at) {
        tx.createUpdate("INSERT INTO source_map_flatten_migrations (project_id, migrated_at) VALUES (:project_id, :migrated_at)")
                .bind("project_id", projectId)
                .bind("migrated_at", at)
                .execute();
    }
}
