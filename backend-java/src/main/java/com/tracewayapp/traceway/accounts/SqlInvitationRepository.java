package com.tracewayapp.traceway.accounts;

import com.tracewayapp.traceway.accounts.Models.Invitation;
import com.tracewayapp.traceway.accounts.Models.InvitationWithInviter;
import com.tracewayapp.traceway.accounts.Models.PendingInvitation;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** SQLite and PostgreSQL. */
@Singleton
public final class SqlInvitationRepository implements InvitationRepository {
    private static final String COLUMNS = "id, organization_id, email, role, token, invited_by, status, expires_at, accepted_at, created_at";

    @Inject
    SqlInvitationRepository() {
}

    @Override
    public Invitation create(Handle tx, int organizationId, String email, String role, int invitedBy, Instant expiresAt) {
        String token = UUID.randomUUID().toString();
        Instant now = Instant.now();
        int id = tx.createUpdate("""
                        INSERT INTO invitations (organization_id, email, role, token, invited_by, status, expires_at, accepted_at, created_at)
                        VALUES (:org_id, :email, :role, :token, :invited_by, 'pending', :expires_at, NULL, :created_at)""")
                .bind("org_id", organizationId).bind("email", email).bind("role", role).bind("token", token)
                .bind("invited_by", invitedBy).bind("expires_at", expiresAt).bind("created_at", now)
                .executeAndReturnGeneratedKeys("id").mapTo(Integer.class).one();
        return new Invitation(id, organizationId, email, role, token, invitedBy, "pending", expiresAt, null, now);
    }

    @Override
    public Optional<Invitation> findByToken(Handle tx, String token) {
        return tx.createQuery("SELECT " + COLUMNS + " FROM invitations WHERE token = :token")
                .bind("token", token).mapTo(Invitation.class).findFirst();
    }

    @Override
    public List<InvitationWithInviter> findByOrganization(Handle tx, int organizationId) {
        return tx.createQuery("""
                        SELECT i.id, i.organization_id, i.email, i.role, i.invited_by, u.name as inviter_name, i.status, i.expires_at, i.accepted_at, i.created_at
                        FROM invitations i
                        JOIN users u ON i.invited_by = u.id
                        WHERE i.organization_id = :org_id AND i.status = 'pending'
                        ORDER BY i.created_at DESC""")
                .bind("org_id", organizationId).mapTo(InvitationWithInviter.class).list();
    }

    @Override
    public boolean markAccepted(Handle tx, int id) {
        return tx.createUpdate("UPDATE invitations SET status = 'accepted', accepted_at = :now WHERE id = :id AND status = 'pending'")
                .bind("now", Instant.now()).bind("id", id).execute() == 1;
    }

    @Override
    public boolean deletePending(Handle tx, int id) {
        return tx.createUpdate("DELETE FROM invitations WHERE id = :id AND status = 'pending'").bind("id", id).execute() == 1;
    }

    @Override
    public boolean hasPendingInvitation(Handle tx, String email, int organizationId) {
        return tx.createQuery("SELECT " + COLUMNS + " FROM invitations WHERE email = :email AND organization_id = :org_id AND status = 'pending'")
                .bind("email", email).bind("org_id", organizationId).mapTo(Invitation.class).findFirst().isPresent();
    }

    @Override
    public Optional<Invitation> findById(Handle tx, int id) {
        return tx.createQuery("SELECT " + COLUMNS + " FROM invitations WHERE id = :id")
                .bind("id", id).mapTo(Invitation.class).findFirst();
    }

    @Override
    public List<PendingInvitation> findPendingByEmail(Handle tx, String email) {
        return tx.createQuery("""
                        SELECT i.id, i.organization_id, o.name as organization_name, u.name as inviter_name, i.role, i.expires_at, i.created_at
                        FROM invitations i
                        JOIN organizations o ON i.organization_id = o.id
                        JOIN users u ON i.invited_by = u.id
                        WHERE LOWER(i.email) = LOWER(:email) AND i.status = 'pending'
                        ORDER BY i.created_at DESC""")
                .bind("email", email).mapTo(PendingInvitation.class).list();
    }
}
