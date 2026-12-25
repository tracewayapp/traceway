package com.tracewayapp.traceway.repositories.transactional;

import com.tracewayapp.traceway.db.SqlTimes;
import com.tracewayapp.traceway.models.accounts.AgentWriteEvent;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** What agents changed, or tried to. SQLite and PostgreSQL. */
@Repository
public class AgentWriteEventRepository {
    private final JdbcClient jdbc;

    AgentWriteEventRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(AgentWriteEvent event) {
        jdbc.sql("""
                        INSERT INTO agent_write_events (id, organization_id, project_id, user_id, credential_kind, credential_ref,
                            method, route, path, status_code, created_at)
                        VALUES (:id, :organization_id, :project_id, :user_id, :credential_kind, :credential_ref, :method, :route,
                            :path, :status_code, :created_at)""")
                .param("id", event.id()).param("organization_id", event.organizationId()).param("project_id", event.projectId())
                .param("user_id", event.userId()).param("credential_kind", event.credentialKind())
                .param("credential_ref", event.credentialRef()).param("method", event.method()).param("route", event.route())
                .param("path", event.path()).param("status_code", event.statusCode())
                .param("created_at", SqlTimes.fixedNano(event.createdAt()))
                .update();
    }

    public int countByOrganization(int organizationId) {
        return jdbc.sql("SELECT COUNT(*) FROM agent_write_events WHERE organization_id = :org_id")
                .param("org_id", organizationId).query(Integer.class).single();
    }

    /** Newest first. The names of what was deleted since are empty. */
    public List<AgentWriteEvent> listByOrganization(int organizationId, int limit, long offset) {
        return jdbc.sql("""
                        SELECT e.id, e.organization_id, e.project_id, COALESCE(p.name, '') AS project_name, e.user_id,
                               COALESCE(u.email, '') AS user_email, e.credential_kind, e.credential_ref,
                               COALESCE(t.name, c.name, '') AS credential_name, e.method, e.route, e.path, e.status_code,
                               CAST(e.created_at AS TEXT) AS created_at
                        FROM agent_write_events e
                        LEFT JOIN projects p ON CAST(p.id AS TEXT) = e.project_id
                        LEFT JOIN users u ON u.id = e.user_id
                        LEFT JOIN personal_access_tokens t ON t.id = e.credential_ref AND e.credential_kind = 'pat'
                        LEFT JOIN oauth_clients c ON c.id = e.credential_ref AND e.credential_kind = 'oauth'
                        WHERE e.organization_id = :org_id
                        ORDER BY e.created_at DESC
                        LIMIT :limit OFFSET :offset""")
                .param("org_id", organizationId).param("limit", limit).param("offset", offset)
                .query(AgentWriteEvent.class).list();
    }

    public int pruneOlderThan(Instant cutoff) {
        return jdbc.sql("DELETE FROM agent_write_events WHERE created_at < :cutoff")
                .param("cutoff", SqlTimes.fixedNano(cutoff)).update();
    }
}
