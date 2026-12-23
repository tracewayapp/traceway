package com.tracewayapp.traceway.monitors.store;

import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.monitors.model.StatusPage;
import org.jdbi.v3.core.Handle;

import java.util.List;
import java.util.Optional;

/** {@code status_pages}. */
public interface StatusPageRepository {
    static StatusPageRepository get() {
        return Repositories.get(StatusPageRepository.class);
    }

    int create(Handle tx, StatusPage page);

    void update(Handle tx, StatusPage page);

    void delete(Handle tx, int id, int organizationId);

    Optional<StatusPage> findByIdForOrganization(Handle tx, int id, int organizationId);

    /** Locks the row on PostgreSQL, so a revision check and the write after it are one step. */
    Optional<StatusPage> findByIdForUpdate(Handle tx, int id, int organizationId);

    List<StatusPage> listByOrganization(Handle tx, int organizationId);

    Optional<StatusPage> findBySlug(Handle tx, String slug);

    /** A private page looks like a missing one. */
    Optional<StatusPage> findPublicBySlug(Handle tx, String slug);

    Optional<StatusPage> findByCustomDomain(Handle tx, String domain);

    Optional<StatusPage> findPublicByCustomDomain(Handle tx, String domain);
}
