package com.tracewayapp.traceway.telemetry.store;

import com.tracewayapp.traceway.telemetry.model.SessionUpsert;

import java.util.List;

/** sessions. */
public interface SessionRepository {
    /** Creates sessions, or updates those the project already has. */
    void upsert(List<SessionUpsert> sessions);
}
