package com.tracewayapp.traceway.auth;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Go's {@code TestVerifyBearer_writeScopeOnlyForAgentWriteCredentials}: who may use {@code /mcp/write}. */
class BearerIdentityTest {
    @BeforeAll
    static void signingKey() {
        Jwt.init("mcpmount-test-secret-0123456789abcdefgh");
    }

    @Test
    void onlyAnAgentWriteCredentialHasTheWriteScope() {
        assertFalse(canWrite(Jwt.generateToken(1, "a@example.com")), "dashboard session");
        assertFalse(canWrite(access(Scopes.READ, "traceway-cli")), "read agent token");
        assertTrue(canWrite(access(Scopes.WRITE, "traceway-cli-write")), "write agent token");
    }

    private static String access(String scope, String client) {
        return Jwt.generateAccessToken(1, "a@example.com", scope, client, Duration.ofMinutes(15));
    }

    private static boolean canWrite(String token) {
        return AppAuth.authenticateBearer(token).hasAgentWriteScope();
    }
}
