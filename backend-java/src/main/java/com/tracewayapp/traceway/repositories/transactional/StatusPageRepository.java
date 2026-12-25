package com.tracewayapp.traceway.repositories.transactional;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Rows;
import com.tracewayapp.traceway.models.synthetics.StatusPage;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Status pages in SQLite or PostgreSQL. */
@Repository
public class StatusPageRepository {
    private static final String TABLE = "status_pages";
    private static final String SELECT = "SELECT id, organization_id, slug, name, is_public, check_ids, description, logo_key, "
            + "custom_domain, created_at, updated_at FROM status_pages";

    private final JdbcClient jdbc;
    private final Db db;

    StatusPageRepository(JdbcClient jdbc, Db db) {
        this.jdbc = jdbc;
        this.db = db;
    }

    public int create(StatusPage page) {
        return Rows.insert(jdbc, TABLE, page);
    }

    public void update(StatusPage page) {
        Rows.update(jdbc, TABLE, page);
    }

    public void delete(int id, int organizationId) {
        jdbc.sql("DELETE FROM status_pages WHERE id = :id AND organization_id = :organization_id")
                .param("id", id).param("organization_id", organizationId).update();
    }

    public Optional<StatusPage> findByIdForOrganization(int id, int organizationId) {
        return findById(id, organizationId, "");
    }

    /** Locks the row on PostgreSQL, so a revision check and the write after it are one step. */
    public Optional<StatusPage> findByIdForUpdate(int id, int organizationId) {
        return findById(id, organizationId, db.isSqlite() ? "" : " FOR NO KEY UPDATE");
    }

    private Optional<StatusPage> findById(int id, int organizationId, String lock) {
        return jdbc.sql(SELECT + " WHERE id = :id AND organization_id = :organization_id" + lock)
                .param("id", id).param("organization_id", organizationId).query(StatusPage.class).optional();
    }

    public List<StatusPage> listByOrganization(int organizationId) {
        return jdbc.sql(SELECT + " WHERE organization_id = :organization_id ORDER BY name ASC, id ASC")
                .param("organization_id", organizationId).query(StatusPage.class).list();
    }

    public Optional<StatusPage> findBySlug(String slug) {
        return find("slug = :value", slug);
    }

    /** A private page looks like a missing one. */
    public Optional<StatusPage> findPublicBySlug(String slug) {
        return find("slug = :value AND is_public = true", slug);
    }

    public Optional<StatusPage> findByCustomDomain(String domain) {
        return find("custom_domain <> '' AND custom_domain = :value", domain);
    }

    public Optional<StatusPage> findPublicByCustomDomain(String domain) {
        return find("custom_domain <> '' AND custom_domain = :value AND is_public = true", domain);
    }

    private Optional<StatusPage> find(String where, String value) {
        return jdbc.sql(SELECT + " WHERE " + where).param("value", value).query(StatusPage.class).optional();
    }
}
