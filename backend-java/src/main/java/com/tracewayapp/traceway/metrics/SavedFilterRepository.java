package com.tracewayapp.traceway.metrics;

import com.tracewayapp.traceway.db.Repositories;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jdbi.v3.core.Handle;

/** saved_filters. */
public interface SavedFilterRepository {
    static SavedFilterRepository get() {
        return Repositories.get(SavedFilterRepository.class);
    }

    /** By name. */
    List<SavedFilter.Listed> list(Handle tx, UUID projectId, String page);

    Optional<SavedFilter> find(Handle tx, UUID projectId, int id);

    int create(Handle tx, SavedFilter filter);

    void update(Handle tx, SavedFilter filter);

    void delete(Handle tx, UUID projectId, int id);
}
