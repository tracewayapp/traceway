package com.tracewayapp.traceway.dto.accounts;

import com.tracewayapp.traceway.models.accounts.PendingInvitation;
import java.time.Instant;

/** An invitation as whoever it was sent to sees it. */
public record PendingInvitationResponse(int id, int organizationId, String organizationName, String inviterName, String role,
        Instant expiresAt, Instant createdAt) {

    public static PendingInvitationResponse of(PendingInvitation invitation) {
        return new PendingInvitationResponse(invitation.id(), invitation.organizationId(), invitation.organizationName(),
                invitation.inviterName(), invitation.role(), invitation.expiresAt(), invitation.createdAt());
    }
}
