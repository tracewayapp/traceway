package com.tracewayapp.traceway.auth;

import at.favre.lib.crypto.bcrypt.BCrypt;
import at.favre.lib.crypto.bcrypt.LongPasswordStrategies;

import java.nio.charset.StandardCharsets;

/**
 * {@code services.HashPassword / CheckPassword}: bcrypt at cost 12 with the {@code $2a$} prefix golang.org/x/crypto
 * writes, so hashes move between the Go and Java servers.
 */
public final class Passwords {
    private Passwords() {}

    static final int COST = 12;
    private static final BCrypt.Hasher HASHER = BCrypt.with(BCrypt.Version.VERSION_2A, LongPasswordStrategies.strict(BCrypt.Version.VERSION_2A));
    private static final BCrypt.Verifyer VERIFYER = BCrypt.verifyer(null, LongPasswordStrategies.none());

    /** Fails for a password over 72 bytes, as Go's bcrypt.GenerateFromPassword does. */
    public static String hash(String password) {
        byte[] bytes = password.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > 72) {
            throw new IllegalArgumentException("bcrypt: password length exceeds 72 bytes");
        }
        return new String(HASHER.hash(COST, bytes), StandardCharsets.UTF_8);
    }

    public static boolean check(String password, String hash) {
        if (hash == null || hash.isEmpty()) {
            return false;
        }
        byte[] bytes = password.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > 72) {
            return false;
        }
        try {
            return VERIFYER.verify(bytes, hash.getBytes(StandardCharsets.UTF_8)).verified;
        } catch (RuntimeException e) {
            return false;
        }
    }
}
