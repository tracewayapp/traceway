package com.tracewayapp.traceway.accounts;

import com.tracewayapp.traceway.accounts.Models.Invitation;
import com.tracewayapp.traceway.accounts.Models.InvitationWithInviter;
import com.tracewayapp.traceway.accounts.Models.PendingInvitation;
import com.tracewayapp.traceway.db.Repositories;
import org.jdbi.v3.core.Handle;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** {@code transactional.InvitationRepository}. */
public interface InvitationRepository {
    static InvitationRepository get() {
        return Repositories.get(InvitationRepository.class);
    }

    Invitation create(Handle tx, int organizationId, String email, String role, int invitedBy, Instant expiresAt);

    Optional<Invitation> findByToken(Handle tx, String token);

    /** Pending invitations of the organization, newest first, with the inviter's name. */
    List<InvitationWithInviter> findByOrganization(Handle tx, int organizationId);

    /** Moves a pending invitation to accepted; false when a revoke or another accept got there first. */
    boolean markAccepted(Handle tx, int id);

    /** Deletes the invitation only while it is pending. */
    boolean deletePending(Handle tx, int id);

    boolean hasPendingInvitation(Handle tx, String email, int organizationId);

    Optional<Invitation> findById(Handle tx, int id);

    /** Pending invitations to an address (any case), newest first; expiry is left to the caller. */
    List<PendingInvitation> findPendingByEmail(Handle tx, String email);
}
