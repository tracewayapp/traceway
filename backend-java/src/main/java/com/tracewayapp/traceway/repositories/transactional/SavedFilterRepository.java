package com.tracewayapp.traceway.repositories.transactional;

import com.tracewayapp.traceway.db.Rows;
import com.tracewayapp.traceway.models.metrics.SavedFilter;
import com.tracewayapp.traceway.models.metrics.SavedFilterWithCreator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** The saved filters of projects. */
@Repository
public class SavedFilterRepository {
    private static final String TABLE = "saved_filters";

    private final JdbcClient jdbc;

    SavedFilterRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** The shared ones and the user's own, by name. */
    public List<SavedFilterWithCreator> list(UUID projectId, String page, int userId) {
        return jdbc.sql("""
                        SELECT sf.id, sf.project_id, sf.owner_id, sf.page, sf.name, sf.query, sf.created_by,
                            sf.created_at, sf.updated_at, u.name AS created_by_name
                        FROM saved_filters sf LEFT JOIN users u ON u.id = sf.created_by
                        WHERE sf.project_id = :project_id AND sf.page = :page
                            AND (sf.owner_id IS NULL OR sf.owner_id = :user_id) ORDER BY sf.name ASC, sf.id ASC""")
                .param("project_id", projectId).param("page", page).param("user_id", userId).query(SavedFilterWithCreator.class).list();
    }

    /** Empty also when it is the personal filter of someone else. */
    public Optional<SavedFilter> find(UUID projectId, int id, int userId) {
        return jdbc.sql("""
                        SELECT id, project_id, owner_id, page, name, query, created_by, created_at, updated_at
                        FROM saved_filters
                        WHERE id = :id AND project_id = :project_id AND (owner_id IS NULL OR owner_id = :user_id)""")
                .param("id", id).param("project_id", projectId).param("user_id", userId).query(SavedFilter.class).optional();
    }

    public int create(SavedFilter filter) {
        return Rows.insert(jdbc, TABLE, filter);
    }

    public void update(SavedFilter filter) {
        Rows.update(jdbc, TABLE, filter);
    }

    public void delete(UUID projectId, int id) {
        jdbc.sql("DELETE FROM saved_filters WHERE id = :id AND project_id = :project_id")
                .param("id", id).param("project_id", projectId).update();
    }
}
