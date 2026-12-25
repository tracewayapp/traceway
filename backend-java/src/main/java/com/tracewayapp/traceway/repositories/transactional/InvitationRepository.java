package com.tracewayapp.traceway.repositories.transactional;

import com.tracewayapp.traceway.models.accounts.Invitation;
import com.tracewayapp.traceway.models.accounts.InvitationWithInviter;
import com.tracewayapp.traceway.models.accounts.PendingInvitation;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** SQLite and PostgreSQL. */
@Repository
public class InvitationRepository {
    private static final String SELECT = """
            SELECT id, organization_id, email, role, token, invited_by, status, expires_at, accepted_at, created_at
            FROM invitations
            """;

    private final JdbcClient jdbc;

    InvitationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Invitation create(int organizationId, String email, String role, int invitedBy, Instant expiresAt) {
        String token = UUID.randomUUID().toString();
        Instant now = Instant.now();
        int id = jdbc.sql("""
                        INSERT INTO invitations (organization_id, email, role, token, invited_by, status, expires_at, created_at)
                        VALUES (:org_id, :email, :role, :token, :invited_by, 'pending', :expires_at, :created_at)
                        RETURNING id""")
                .param("org_id", organizationId).param("email", email).param("role", role).param("token", token)
                .param("invited_by", invitedBy).param("expires_at", expiresAt).param("created_at", now)
                .query(Integer.class).single();
        return new Invitation(id, organizationId, email, role, token, invitedBy, "pending", expiresAt, null, now);
    }

    public Optional<Invitation> findByToken(String token) {
        return jdbc.sql(SELECT + "WHERE token = :token")
                .param("token", token).query(Invitation.class).optional();
    }

    /** Pending invitations of the organization, newest first, with the inviter's name. */
    public List<InvitationWithInviter> findPendingByOrganization(int organizationId) {
        return jdbc.sql("""
                        SELECT i.id, i.organization_id, i.email, i.role, i.invited_by, u.name AS inviter_name, i.status,
                               i.expires_at, i.accepted_at, i.created_at
                        FROM invitations i
                        JOIN users u ON i.invited_by = u.id
                        WHERE i.organization_id = :org_id AND i.status = 'pending'
                        ORDER BY i.created_at DESC""")
                .param("org_id", organizationId).query(InvitationWithInviter.class).list();
    }

    /** Moves a pending invitation to accepted; false when a revoke or another accept got there first. */
    public boolean markAccepted(int id) {
        return jdbc.sql("UPDATE invitations SET status = 'accepted', accepted_at = :now WHERE id = :id AND status = 'pending'")
                .param("now", Instant.now()).param("id", id).update() == 1;
    }

    /** Deletes the invitation only while it is pending. */
    public boolean deletePending(int id) {
        return jdbc.sql("DELETE FROM invitations WHERE id = :id AND status = 'pending'").param("id", id).update() == 1;
    }

    public boolean hasPendingInvitation(String email, int organizationId) {
        return jdbc.sql("""
                        SELECT COUNT(*) FROM invitations
                        WHERE email = :email AND organization_id = :org_id AND status = 'pending'""")
                .param("email", email).param("org_id", organizationId).query(Integer.class).single() > 0;
    }

    public Optional<Invitation> findById(int id) {
        return jdbc.sql(SELECT + "WHERE id = :id")
                .param("id", id).query(Invitation.class).optional();
    }

    /** Pending invitations to an address (any case), newest first; expiry is left to the caller. */
    public List<PendingInvitation> findPendingByEmail(String email) {
        return jdbc.sql("""
                        SELECT i.id, i.organization_id, o.name AS organization_name, u.name AS inviter_name, i.role,
                               i.expires_at, i.created_at
                        FROM invitations i
                        JOIN organizations o ON i.organization_id = o.id
                        JOIN users u ON i.invited_by = u.id
                        WHERE LOWER(i.email) = LOWER(:email) AND i.status = 'pending'
                        ORDER BY i.created_at DESC""")
                .param("email", email).query(PendingInvitation.class).list();
    }
}
