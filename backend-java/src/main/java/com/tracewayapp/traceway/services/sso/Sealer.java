package com.tracewayapp.traceway.services.sso;

import com.tracewayapp.traceway.util.AuthTokens;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.Optional;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Encrypts and signs short values as the Go server's {@code gorilla/securecookie} does, so that either server opens what the
 * other one sealed: {@code base64(time|base64(iv, AES-256-CTR)|HMAC-SHA256)}.
 */
final class Sealer {
    private static final int IV_BYTES = 16;
    private static final int MAC_BYTES = 32;
    private static final Duration LIFETIME = Duration.ofDays(30);

    private final String name;
    private final SecretKeySpec signing;
    private final SecretKeySpec encryption;

    /** @param name what the values are for; those of another name are refused */
    Sealer(String name, String secret) {
        this.name = name;
        this.signing = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
        try {
            this.encryption = new SecretKeySpec(MessageDigest.getInstance("SHA-256")
                    .digest((secret + ":oauth-session-encryption").getBytes(StandardCharsets.UTF_8)), "AES");
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    String seal(byte[] value, Instant now) {
        byte[] iv = AuthTokens.randomBytes(IV_BYTES);
        ByteArrayOutputStream encrypted = new ByteArrayOutputStream();
        encrypted.writeBytes(iv);
        encrypted.writeBytes(crypt(Cipher.ENCRYPT_MODE, iv, value));
        String signed = now.getEpochSecond() + "|" + Base64.getUrlEncoder().encodeToString(encrypted.toByteArray());
        ByteArrayOutputStream sealed = new ByteArrayOutputStream();
        sealed.writeBytes((signed + "|").getBytes(StandardCharsets.US_ASCII));
        sealed.writeBytes(mac(signed));
        return Base64.getUrlEncoder().encodeToString(sealed.toByteArray());
    }

    /** Empty when the value was not sealed with this secret for this name, or long ago. */
    Optional<byte[]> open(String value, Instant now) {
        try {
            byte[] sealed = Base64.getUrlDecoder().decode(value);
            int end = sealed.length - MAC_BYTES - 1;
            if (end < 0) {
                return Optional.empty();
            }
            String signed = new String(sealed, 0, end, StandardCharsets.ISO_8859_1);
            if (sealed[end] != '|' || !MessageDigest.isEqual(mac(signed), Arrays.copyOfRange(sealed, end + 1, sealed.length))) {
                return Optional.empty();
            }
            int bar = signed.indexOf('|');
            byte[] encrypted = Base64.getUrlDecoder().decode(signed.substring(bar + 1));
            if (Long.parseLong(signed.substring(0, bar)) < now.minus(LIFETIME).getEpochSecond()) {
                return Optional.empty();
            }
            return Optional.of(crypt(Cipher.DECRYPT_MODE, Arrays.copyOf(encrypted, IV_BYTES),
                    Arrays.copyOfRange(encrypted, IV_BYTES, encrypted.length)));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    private byte[] mac(String signed) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(signing);
            return mac.doFinal((name + "|" + signed).getBytes(StandardCharsets.ISO_8859_1));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private byte[] crypt(int mode, byte[] iv, byte[] value) {
        try {
            Cipher cipher = Cipher.getInstance("AES/CTR/NoPadding");
            cipher.init(mode, encryption, new IvParameterSpec(iv));
            return cipher.doFinal(value);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
