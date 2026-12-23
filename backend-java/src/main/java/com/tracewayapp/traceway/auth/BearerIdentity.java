package com.tracewayapp.traceway.auth;

import java.time.Instant;

/**
 * Who a dashboard request authenticated as ({@code middleware.BearerIdentity}). Every credential but a dashboard
 * session is an agent credential with a scope.
 */
public record BearerIdentity(int userId, String email, Instant expires, String scope, String credentialKind,
                             String credentialRef) {
    public static final String SESSION = "session";
    public static final String PAT = "pat";
    public static final String OAUTH = "oauth";

    public boolean isAgent() {
        return !SESSION.equals(credentialKind);
    }

    /** An agent credential carrying the write scope (never a dashboard session). */
    public boolean hasAgentWriteScope() {
        return isAgent() && Scopes.WRITE.equals(scope);
    }
}
