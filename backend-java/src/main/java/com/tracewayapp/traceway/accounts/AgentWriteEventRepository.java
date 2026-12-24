package com.tracewayapp.traceway.accounts;

import com.tracewayapp.traceway.accounts.Models.AgentWriteEvent;
import com.tracewayapp.traceway.db.Repositories;
import org.jdbi.v3.core.Handle;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** {@code transactional.AgentWriteEventRepository}: the audit log of agent writes. */
public interface AgentWriteEventRepository {
    static AgentWriteEventRepository get() {
        return Repositories.get(AgentWriteEventRepository.class);
    }

    void insert(Handle tx, AgentWriteEvent e);

    record Page(List<AgentWriteEvent> events, int total) {}

    Page listByOrganization(Handle h, int organizationId, long page, int pageSize);

    int pruneOlderThan(Handle tx, Instant cutoff);

    /** SQLite and PostgreSQL. */
    final class Sql implements AgentWriteEventRepository {
        @Override
        public void insert(Handle tx, AgentWriteEvent e) {
            tx.createUpdate("""
                            INSERT INTO agent_write_events (id, organization_id, project_id, user_id, credential_kind, credential_ref, method, route, path, status_code, created_at)
                            VALUES (:id, :organization_id, :project_id, :user_id, :credential_kind, :credential_ref, :method, :route, :path, :status_code, :created_at)""")
                    .bind("id", e.id()).bind("organization_id", e.organizationId()).bind("project_id", e.projectId())
                    .bind("user_id", e.userId()).bind("credential_kind", e.credentialKind())
                    .bind("credential_ref", e.credentialRef()).bind("method", e.method()).bind("route", e.route())
                    .bind("path", e.path()).bind("status_code", e.statusCode())
                    .bind("created_at", AuthTokens.formatTime(e.createdAt()))
                    .execute();
        }

        record Row(String id, int organizationId, String projectId, String projectName, int userId, String userEmail,
                   String credentialKind, String credentialRef, String credentialName, String method, String route,
                   String path, int statusCode, String createdAt) {}

        @Override
        public Page listByOrganization(Handle h, int organizationId, long page, int pageSize) {
            int total = h.createQuery("SELECT COUNT(*) FROM agent_write_events WHERE organization_id = :org_id")
                    .bind("org_id", organizationId).mapTo(Integer.class).one();
            List<Row> rows = h.createQuery("""
                            SELECT e.id, e.organization_id, e.project_id, COALESCE(p.name, '') AS project_name, e.user_id, COALESCE(u.email, '') AS user_email,
                            		e.credential_kind, e.credential_ref, COALESCE(t.name, c.name, '') AS credential_name, e.method, e.route, e.path, e.status_code, CAST(e.created_at AS TEXT) AS created_at
                            	FROM agent_write_events e
                            	LEFT JOIN projects p ON CAST(p.id AS TEXT) = e.project_id
                            	LEFT JOIN users u ON u.id = e.user_id
                            	LEFT JOIN personal_access_tokens t ON t.id = e.credential_ref AND e.credential_kind = 'pat'
                            	LEFT JOIN oauth_clients c ON c.id = e.credential_ref AND e.credential_kind = 'oauth'
                            	WHERE e.organization_id = :org_id
                            	ORDER BY e.created_at DESC
                            	LIMIT :limit OFFSET :offset""")
                    .bind("org_id", organizationId).bind("limit", pageSize).bind("offset", (page - 1) * pageSize)
                    .mapTo(Row.class).list();
            List<AgentWriteEvent> events = new ArrayList<>(rows.size());
            for (Row r : rows) {
                events.add(new AgentWriteEvent(r.id(), r.organizationId(), r.projectId(), r.projectName(), r.userId(),
                        r.userEmail(), r.credentialKind(), r.credentialRef(), r.credentialName(), r.method(), r.route(),
                        r.path(), r.statusCode(), AuthTokens.parseTime(r.createdAt())));
            }
            return new Page(events, total);
        }

        @Override
        public int pruneOlderThan(Handle tx, Instant cutoff) {
            return tx.createUpdate("DELETE FROM agent_write_events WHERE created_at < :cutoff")
                    .bind("cutoff", AuthTokens.formatTime(cutoff)).execute();
        }
    }
}
