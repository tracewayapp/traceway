package com.tracewayapp.traceway.metrics;

import com.tracewayapp.traceway.db.Rows;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jdbi.v3.core.Handle;

@Singleton
public final class SqlSavedFilterRepository implements SavedFilterRepository {
    private static final String TABLE = "saved_filters";

    @Inject
    SqlSavedFilterRepository() {
}

    @Override
    public List<SavedFilter.Listed> list(Handle tx, UUID projectId, String page) {
        return tx.createQuery("""
                        SELECT sf.id, sf.project_id, sf.page, sf.name, sf.query, sf.created_by, sf.created_at, sf.updated_at,
                            u.name AS created_by_name
                        FROM saved_filters sf LEFT JOIN users u ON u.id = sf.created_by
                        WHERE sf.project_id = :project_id AND sf.page = :page ORDER BY sf.name ASC, sf.id ASC""")
                .bind("project_id", projectId).bind("page", page).mapTo(SavedFilter.Listed.class).list();
    }

    @Override
    public Optional<SavedFilter> find(Handle tx, UUID projectId, int id) {
        return tx.createQuery("""
                        SELECT id, project_id, page, name, query, created_by, created_at, updated_at FROM saved_filters
                        WHERE id = :id AND project_id = :project_id""")
                .bind("id", id).bind("project_id", projectId).mapTo(SavedFilter.class).findOne();
    }

    @Override
    public int create(Handle tx, SavedFilter filter) {
        return Rows.insert(tx, TABLE, filter);
    }

    @Override
    public void update(Handle tx, SavedFilter filter) {
        Rows.update(tx, TABLE, filter);
    }

    @Override
    public void delete(Handle tx, UUID projectId, int id) {
        tx.createUpdate("DELETE FROM saved_filters WHERE id = :id AND project_id = :project_id")
                .bind("id", id).bind("project_id", projectId).execute();
    }
}
