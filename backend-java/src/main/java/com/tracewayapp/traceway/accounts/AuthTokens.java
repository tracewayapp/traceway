package com.tracewayapp.traceway.accounts;

import com.tracewayapp.traceway.db.SqlTimes;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;

/**
 * {@code transactional/shared/auth_tokens.go} and {@code authserver/tokens.go}: how auth tokens are generated, hashed
 * and timestamped. Every backend stores the SHA-256 hex of a token and its times in
 * {@code 2006-01-02T15:04:05.000000000Z} text, so tokens survive a switch of server.
 */
public final class AuthTokens {
    private AuthTokens() {}

    private static final SecureRandom RANDOM = new SecureRandom();

    public static String hash(String plaintext) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(plaintext.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** {@code FormatAuthTime}. */
    public static String formatTime(Instant t) {
        return SqlTimes.fixedNano(t);
    }

    /** {@code ParseAuthTime}: null for null or empty. */
    public static Instant parseTime(String s) {
        return SqlTimes.parse(s);
    }

    public static byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        RANDOM.nextBytes(b);
        return b;
    }

    /** {@code newOpaqueToken}: prefix plus 32 random bytes, base64url without padding. */
    public static String opaque(String prefix) {
        return prefix + Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes(32));
    }

    /** {@code NewPATToken}: {@code tww_} for write tokens, {@code twp_} for read tokens. */
    public static String newPat(String scope) {
        return opaque(com.tracewayapp.traceway.auth.Scopes.WRITE.equals(scope) ? "tww_" : "twp_");
    }
}
