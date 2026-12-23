package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.telemetry.model.SessionUpsert;

import java.util.List;

/** sessions. */
public interface SessionRepository {
    static SessionRepository get() {
        return Repositories.get(SessionRepository.class);
    }

    /** Creates sessions, or updates those the project already has. */
    void upsert(List<SessionUpsert> sessions);
}
