package com.tracewayapp.traceway.auth;

import com.tracewayapp.traceway.app.Parts;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Db;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Go's {@code TestVerifyBearer_writeScopeOnlyForAgentWriteCredentials}: who may use {@code /mcp/write}. */
class BearerIdentityTest {
    private static final Parts PARTS = Parts.of(new Config(Storage.SQLITE, name -> name.equals("JWT_SECRET")
            ? "mcpmount-test-secret-0123456789abcdefgh" : ""), Db.of(Storage.SQLITE, null, null, null));
    private static final Jwt JWT = PARTS.get(Jwt.class);

    @Test
    void onlyAnAgentWriteCredentialHasTheWriteScope() {
        assertFalse(canWrite(JWT.generateToken(1, "a@example.com")), "dashboard session");
        assertFalse(canWrite(access(Scopes.READ, "traceway-cli")), "read agent token");
        assertTrue(canWrite(access(Scopes.WRITE, "traceway-cli-write")), "write agent token");
    }

    private static String access(String scope, String client) {
        return JWT.generateAccessToken(1, "a@example.com", scope, client, Duration.ofMinutes(15));
    }

    private static boolean canWrite(String token) {
        return PARTS.get(AppAuth.class).authenticateBearer(token).hasAgentWriteScope();
    }
}
