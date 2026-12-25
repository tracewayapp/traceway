package com.tracewayapp.traceway.repositories.transactional;

import com.tracewayapp.traceway.models.dashboards.DashboardTemplate;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** The templates of the gallery, which migrations put there. */
@Repository
public class DashboardTemplateRepository {
    private static final String SELECT = "SELECT id, key, name, description, category, definition, created_at, updated_at"
            + " FROM dashboard_templates ";

    private final JdbcClient jdbc;

    DashboardTemplateRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<DashboardTemplate> findAll() {
        return jdbc.sql(SELECT + "ORDER BY category ASC, name ASC").query(DashboardTemplate.class).list();
    }

    public Optional<DashboardTemplate> findByKey(String key) {
        return jdbc.sql(SELECT + "WHERE key = :key").param("key", key).query(DashboardTemplate.class).optional();
    }
}
