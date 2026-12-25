package com.tracewayapp.traceway.security;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Storage;
import java.time.Instant;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JwtTest {
    static final String SECRET = "java-port-test-secret-0123456789abcdef";
    /** Signed by golang-jwt v5 (the Go server's library) with SECRET: a session and a scoped CLI token. */
    static final String GO_SESSION = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJ1c2VySWQiOjcsImVtYWlsIjoiYVx1MDAzY2JcdTAwM2VAZXhhbXBsZS5jb20iLCJleHAiOjQ5NTE2MDAwMDAsIm5iZiI6MTc5ODAwMDAwMCwiaWF0IjoxNzk4MDAwMDAwfQ.izaojx7ClBdyo4NGLB3b8-ygkalsOuvKzYmaJtNkCoM";
    static final String GO_SCOPED = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJ1c2VySWQiOjMsImVtYWlsIjoieEB5LnoiLCJzY29wZSI6InRyYWNld2F5OnJlYWQiLCJjaWQiOiJ0cmFjZXdheS1jbGkiLCJleHAiOjQ5NTE2MDAwMDAsIm5iZiI6MTc5ODAwMDAwMCwiaWF0IjoxNzk4MDAwMDAwfQ.u_d4BU2UsdVEYll0NFhwXMN8Mso6QNDmiRdZQ7tGY0o";

    private final Jwt jwt = new Jwt(settings(SECRET));

    static Config settings(String secret) {
        return new Config(Storage.SQLITE, name -> name.equals("JWT_SECRET") ? secret : "");
    }

    @Test
    void signsLikeGo() {
        Instant iat = Instant.ofEpochSecond(1798000000);
        Instant exp = Instant.ofEpochSecond(4951600000L);
        assertEquals(jwt.validate(GO_SESSION), jwt.validate(jwt.sign(7, "a<b>@example.com", "", "", iat, exp)));
        assertEquals(GO_SCOPED, jwt.sign(3, "x@y.z", "traceway:read", "traceway-cli", iat, exp));
    }

    @Test
    void validatesGoTokens() {
        Jwt.Claims session = jwt.validate(GO_SESSION);
        assertNotNull(session);
        assertEquals(7, session.userId());
        assertEquals("a<b>@example.com", session.email());
        assertEquals("", session.scope());
        Jwt.Claims scoped = jwt.validate(GO_SCOPED);
        assertEquals("traceway:read", scoped.scope());
        assertEquals("traceway-cli", scoped.clientId());
    }

    @Test
    void rejectsForgedExpiredAndMalformed() {
        assertNull(jwt.validate(GO_SESSION.substring(0, GO_SESSION.length() - 2) + "AA"));
        assertNull(jwt.validate("a.b"));
        assertNull(jwt.validate("not-a-token"));
        String expired = jwt.sign(1, "e@x.io", "", "", Instant.now().minusSeconds(100), Instant.now().minusSeconds(1));
        assertNull(jwt.validate(expired));
        String fresh = jwt.generateToken(1, "e@x.io");
        assertEquals(1, jwt.validate(fresh).userId());
    }

    @Test
    void refusesWeakAndRetiredSecrets() {
        assertThrows(IllegalArgumentException.class, () -> Jwt.requireUsable(""));
        assertThrows(IllegalArgumentException.class, () -> Jwt.requireUsable("s".repeat(31)));
        assertThrows(IllegalArgumentException.class, () -> Jwt.requireUsable("Xt7Kj2mP9qLwNc4rVb8sYd3hFgAeZuCpDnRoWxMvBa5k"));
        assertThrows(IllegalArgumentException.class, () -> Jwt.requireUsable("traceway-dev-secret-key-min-32-chars!"));
        Jwt.requireUsable(SECRET);
    }

    @Test
    void bcryptMatchesGo() {
        String go = "$2a$12$EI4ANzdQqKHIe2973mAa4.p9Fz73nSyLdZM6Tq.U25Hq61M/y530W";
        assertTrue(Passwords.check("testing-123", go));
        assertTrue(!Passwords.check("testing-124", go));
        String hash = Passwords.hash("testing-123");
        assertTrue(hash.startsWith("$2a$12$"));
        assertTrue(Passwords.check("testing-123", hash));
    }
}
