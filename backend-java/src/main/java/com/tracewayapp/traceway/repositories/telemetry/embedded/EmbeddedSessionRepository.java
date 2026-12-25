package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.EmbeddedStorage;
import com.tracewayapp.traceway.models.telemetry.SessionUpsert;
import com.tracewayapp.traceway.repositories.telemetry.AttributeText;
import com.tracewayapp.traceway.repositories.telemetry.SessionRepository;
import java.util.List;
import org.springframework.stereotype.Repository;

@Repository
@EmbeddedStorage
public class EmbeddedSessionRepository implements SessionRepository {
    private static final String UPSERT = """
            INSERT INTO sessions (id, project_id, started_at, ended_at, duration, client_ip, attributes, app_version, server_name, trace_id)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(id) DO UPDATE SET
              ended_at = COALESCE(excluded.ended_at, sessions.ended_at),
              duration = CASE WHEN excluded.duration > 0 THEN excluded.duration ELSE sessions.duration END,
              attributes = excluded.attributes,
              app_version = excluded.app_version,
              server_name = excluded.server_name,
              trace_id = excluded.trace_id
            WHERE sessions.project_id = excluded.project_id""";

    private final EmbeddedInserts embeddedInserts;

    EmbeddedSessionRepository(EmbeddedInserts embeddedInserts) {
        this.embeddedInserts = embeddedInserts;
    }

    @Override
    public void upsert(List<SessionUpsert> sessions) {
        embeddedInserts.run(UPSERT, sessions, s -> new Object[] {
                s.id(), s.projectId(), s.startedAt(), s.endedAt(), s.duration(), s.clientIP(),
                AttributeText.json(s.attributes()), s.appVersion(), s.serverName(), s.traceId()});
    }
}
