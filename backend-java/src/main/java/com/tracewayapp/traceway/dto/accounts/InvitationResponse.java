package com.tracewayapp.traceway.dto.accounts;

import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.models.accounts.InvitationWithInviter;
import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** An invitation as the administrators of its organization see it: without the token that accepts it. */
public record InvitationResponse(int id, int organizationId, String email, String role, int invitedBy, String inviterName,
        String status, Instant expiresAt, @OmitEmpty @Nullable Instant acceptedAt, Instant createdAt) {

    public static InvitationResponse of(InvitationWithInviter invitation) {
        return new InvitationResponse(invitation.id(), invitation.organizationId(), invitation.email(), invitation.role(),
                invitation.invitedBy(), invitation.inviterName(), invitation.status(), invitation.expiresAt(),
                invitation.acceptedAt(), invitation.createdAt());
    }

    public static List<InvitationResponse> listOf(List<InvitationWithInviter> invitations) {
        return invitations.stream().map(InvitationResponse::of).toList();
    }
}
