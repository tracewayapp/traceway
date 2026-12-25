package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.SessionUpsert;
import java.util.List;

/** sessions. */
public interface SessionRepository {
    /** Creates sessions, or updates those the project already has. */
    void upsert(List<SessionUpsert> sessions);
}
