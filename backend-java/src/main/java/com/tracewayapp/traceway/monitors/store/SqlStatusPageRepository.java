package com.tracewayapp.traceway.monitors.store;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Rows;
import com.tracewayapp.traceway.monitors.model.StatusPage;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;

import java.util.List;
import java.util.Optional;

/** Status pages in SQLite or PostgreSQL. */
@Singleton
public final class SqlStatusPageRepository implements StatusPageRepository {
    private static final String TABLE = "status_pages";
    private static final String SELECT = "SELECT id, organization_id, slug, name, is_public, check_ids, description, logo_key, "
            + "custom_domain, created_at, updated_at FROM status_pages";

    private final Db db;

    @Inject
    SqlStatusPageRepository(Db db) {
        this.db = db;
    }

    @Override
    public int create(Handle tx, StatusPage page) {
        return Rows.insert(tx, TABLE, page);
    }

    @Override
    public void update(Handle tx, StatusPage page) {
        Rows.update(tx, TABLE, page);
    }

    @Override
    public void delete(Handle tx, int id, int organizationId) {
        tx.createUpdate("DELETE FROM status_pages WHERE id = :id AND organization_id = :organization_id")
                .bind("id", id).bind("organization_id", organizationId).execute();
    }

    @Override
    public Optional<StatusPage> findByIdForOrganization(Handle tx, int id, int organizationId) {
        return findById(tx, id, organizationId, "");
    }

    @Override
    public Optional<StatusPage> findByIdForUpdate(Handle tx, int id, int organizationId) {
        return findById(tx, id, organizationId, db.isSqlite() ? "" : " FOR NO KEY UPDATE");
    }

    private static Optional<StatusPage> findById(Handle tx, int id, int organizationId, String lock) {
        return tx.createQuery(SELECT + " WHERE id = :id AND organization_id = :organization_id" + lock)
                .bind("id", id).bind("organization_id", organizationId).mapTo(StatusPage.class).findFirst();
    }

    @Override
    public List<StatusPage> listByOrganization(Handle tx, int organizationId) {
        return tx.createQuery(SELECT + " WHERE organization_id = :organization_id ORDER BY name ASC, id ASC")
                .bind("organization_id", organizationId).mapTo(StatusPage.class).list();
    }

    @Override
    public Optional<StatusPage> findBySlug(Handle tx, String slug) {
        return find(tx, "slug = :value", slug);
    }

    @Override
    public Optional<StatusPage> findPublicBySlug(Handle tx, String slug) {
        return find(tx, "slug = :value AND is_public = true", slug);
    }

    @Override
    public Optional<StatusPage> findByCustomDomain(Handle tx, String domain) {
        return find(tx, "custom_domain <> '' AND custom_domain = :value", domain);
    }

    @Override
    public Optional<StatusPage> findPublicByCustomDomain(Handle tx, String domain) {
        return find(tx, "custom_domain <> '' AND custom_domain = :value AND is_public = true", domain);
    }

    private static Optional<StatusPage> find(Handle tx, String where, String value) {
        return tx.createQuery(SELECT + " WHERE " + where).bind("value", value).mapTo(StatusPage.class).findFirst();
    }
}
