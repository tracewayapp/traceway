package com.tracewayapp.traceway.dashboards;

import com.tracewayapp.traceway.dashboards.DashboardModels.DashboardTemplate;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.List;
import java.util.Optional;
import org.jdbi.v3.core.Handle;

/** SQLite and PostgreSQL. */
@Singleton
final class SqlDashboardTemplateRepository implements DashboardTemplateRepository {
    private static final String SELECT = "SELECT id, key, name, description, category, definition, created_at, updated_at"
            + " FROM dashboard_templates ";

    @Inject
    SqlDashboardTemplateRepository() {
}

    @Override
    public List<DashboardTemplate> findAll(Handle tx) {
        return tx.createQuery(SELECT + "ORDER BY category ASC, name ASC").mapTo(DashboardTemplate.class).list();
    }

    @Override
    public Optional<DashboardTemplate> findByKey(Handle tx, String key) {
        return tx.createQuery(SELECT + "WHERE key = :key").bind("key", key).mapTo(DashboardTemplate.class).findFirst();
    }
}
