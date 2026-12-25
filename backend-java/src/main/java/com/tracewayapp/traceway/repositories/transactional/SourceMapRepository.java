package com.tracewayapp.traceway.repositories.transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** The main database, SQLite or PostgreSQL. */
@Repository
public class SourceMapRepository {
    public record StoredMap(String fileName, String storageKey) {}

    private final JdbcClient jdbc;

    SourceMapRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** The projects whose source maps still have to be moved. */
    public List<UUID> versionedProjects() {
        return jdbc.sql("SELECT DISTINCT project_id FROM source_maps WHERE project_id NOT IN "
                + "(SELECT project_id FROM source_map_flatten_migrations)").query(UUID.class).list();
    }

    /** The last upload of every file. */
    public List<StoredMap> newestFiles(UUID projectId) {
        return jdbc.sql("SELECT s.file_name, s.storage_key FROM source_maps s JOIN (SELECT file_name, "
                        + "MAX(uploaded_at) AS mx FROM source_maps WHERE project_id = :project_id GROUP BY file_name) g "
                        + "ON s.file_name = g.file_name AND s.uploaded_at = g.mx WHERE s.project_id = :project_id")
                .param("project_id", projectId)
                .query(StoredMap.class)
                .list();
    }

    public void markFlattened(UUID projectId, Instant at) {
        jdbc.sql("INSERT INTO source_map_flatten_migrations (project_id, migrated_at) VALUES (:project_id, :migrated_at)")
                .param("project_id", projectId)
                .param("migrated_at", at)
                .update();
    }
}
