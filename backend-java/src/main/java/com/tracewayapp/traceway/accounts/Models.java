package com.tracewayapp.traceway.accounts;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tracewayapp.traceway.json.OmitEmpty;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** The account models of {@code app/models} (user, organization, invitation, tokens), in Go field order. */
public final class Models {
    private Models() {}

    /** {@code models.User}: the row of {@code users} (the password and reset fields never serialize). */
    public record User(int id, String email, String name, String password, Instant createdAt, String oauthProvider,
                       String oauthUserId, String avatarUrl, Instant emailVerifiedAt) {
        public static final String COLUMNS = "id, email, name, password, created_at, oauth_provider, oauth_user_id, avatar_url, email_verified_at";

        public UserResponse toResponse() {
            return new UserResponse(id, email, name, createdAt);
        }
    }

    /** A user with the password-reset columns ({@code FindByPasswordResetToken}). */
    public record UserWithReset(int id, String email, String name, String password, Instant createdAt,
                                String oauthProvider, String oauthUserId, String avatarUrl, Instant emailVerifiedAt,
                                String passwordResetToken, Instant passwordResetExpiresAt,
                                Instant passwordResetRequestedAt) {}

    /** {@code models.UserResponse}. */
    public record UserResponse(int id, String email, String name, Instant createdAt) {}

    /** {@code models.Organization}. */
    public record Organization(int id, String name, String timezone, Instant createdAt) {}

    /** {@code models.OrganizationMember}. */
    public record OrganizationMember(int id, String email, String name, String role, Instant createdAt) {}

    /** {@code models.UserOrganizationResponse}. */
    public record UserOrganization(int id, String name, String role, String timezone) {}

    /** {@code models.AgentGrantOrganization}. */
    public record AgentGrantOrganization(int id, String name, String role, boolean agentWriteEnabled, int projectCount) {}

    /** {@code models.Invitation} (the token never serializes). */
    public record Invitation(int id, int organizationId, String email, String role, String token, int invitedBy,
                             String status, Instant expiresAt, Instant acceptedAt, Instant createdAt) {}

    /** {@code models.InvitationWithInviter}. */
    public record InvitationWithInviter(int id, int organizationId, String email, String role, int invitedBy,
                                        String inviterName, String status, Instant expiresAt,
                                        @OmitEmpty Instant acceptedAt, Instant createdAt) {}

    /** {@code models.PendingInvitation}. */
    public record PendingInvitation(int id, int organizationId, String organizationName, String inviterName,
                                    String role, Instant expiresAt, Instant createdAt) {}

    /** {@code models.MemberProjectRole}. */
    public record MemberProjectRole(UUID projectId, String name, String framework, String role) {}

    /** {@code models.PersonalAccessToken} as listed. */
    public record PersonalAccessToken(String id, String prefix, String name, String scope, Instant lastUsedAt,
                                      Instant expiresAt, Instant createdAt) {}

    /** {@code shared.ActivePAT}: what authentication needs of a token. */
    public record ActivePat(String id, int userId, String email, String scope, Instant lastUsedAt) {}

    /** {@code models.AgentWriteEvent}. */
    public record AgentWriteEvent(String id, int organizationId, String projectId, String projectName, int userId,
                                  String userEmail, String credentialKind, String credentialRef, String credentialName,
                                  String method, String route, String path, int statusCode, Instant createdAt) {}

    /** {@code models.LoginResponse}. */
    public record LoginResponse(String token, @OmitEmpty String refreshToken, @OmitEmpty int expiresIn, UserResponse user,
                                List<com.tracewayapp.traceway.projects.ProjectView> projects,
                                List<UserOrganization> organizations) {}

    /** {@code models.RegisterResponse}. */
    public record RegisterResponse(String token, UserResponse user,
                                   @OmitEmpty com.tracewayapp.traceway.projects.ProjectView project,
                                   List<com.tracewayapp.traceway.projects.ProjectView> projects,
                                   List<UserOrganization> organizations) {}

    /** {@code models.TokenSetResponse}. */
    public record TokenSet(@JsonProperty("access_token") String accessToken,
                           @JsonProperty("refresh_token") String refreshToken,
                           @JsonProperty("token_type") String tokenType,
                           @JsonProperty("expires_in") int expiresIn,
                           @OmitEmpty String email, @OmitEmpty String scope) {}
}
