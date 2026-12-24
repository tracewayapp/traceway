package com.tracewayapp.traceway.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.json.GoJson;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Set;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * {@code services.InitJWT / GenerateToken / ValidateToken}: HS256 tokens byte-compatible with golang-jwt v5, so a
 * session issued by the Go server is valid here and the other way round.
 *
 * <p>Claims, in Go's field order: {@code userId}, {@code email}, {@code scope} and {@code cid} (omitted when empty),
 * then the registered claims {@code exp}, {@code nbf}, {@code iat} as whole seconds.
 */
@Singleton
public final class Jwt {
    /** SHA-256 of signing keys that once shipped in the repository; they are refused. */
    private static final Set<String> RETIRED_SECRET_DIGESTS = Set.of(
            "87710a3651ef56a2d43bfaafce1ee73dc8228c3c071788c8165bcf313e873127",
            "e7e45a50bcc0f78bf9cf470d4600937c1eeb0bda41d7eba67e3951a536f39221");

    public static final Duration SESSION_TTL = Duration.ofDays(7);
    private static final String HEADER = b64("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));

    private final byte[] secret;

    /** The decoded claims of a valid token. */
    public record Claims(int userId, String email, String scope, String clientId, Instant expiresAt, Instant issuedAt,
                         Instant notBefore) {}

    @Inject
    Jwt(Config config) {
        requireUsable(config.jwtSecret);
        secret = config.jwtSecret.getBytes(StandardCharsets.UTF_8);
    }

    /** {@code InitJWT}: refuses a secret sessions must not be signed with; the message is what run.go prints before exiting. */
    public static void requireUsable(String jwtSecret) {
        if (jwtSecret == null || jwtSecret.isEmpty()) {
            throw new IllegalArgumentException("JWT_SECRET environment variable is not set");
        }
        if (jwtSecret.length() < 32) {
            throw new IllegalArgumentException("JWT_SECRET must be at least 32 characters");
        }
        if (RETIRED_SECRET_DIGESTS.contains(sha256Hex(jwtSecret))) {
            throw new IllegalArgumentException("JWT_SECRET uses a publicly known default; generate a unique secret");
        }
    }

    static String sha256Hex(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A dashboard session: 7 days, no scope. */
    public String generateToken(int userId, String email) {
        return generate(userId, email, "", "", SESSION_TTL);
    }

    /** An agent access token carrying a scope and the OAuth client id. */
    public String generateAccessToken(int userId, String email, String scope, String clientId, Duration ttl) {
        return generate(userId, email, scope, clientId, ttl);
    }

    private String generate(int userId, String email, String scope, String clientId, Duration ttl) {
        Instant now = Instant.now();
        return sign(userId, email, scope, clientId, now, now.plus(ttl));
    }

    /** The token golang-jwt signs for these claims (times truncated to seconds). */
    String sign(int userId, String email, String scope, String clientId, Instant issued, Instant expires) {
        long now = issued.getEpochSecond();
        StringBuilder payload = new StringBuilder("{\"userId\":").append(userId)
                .append(",\"email\":").append(GoJson.encodeString(email));
        if (!scope.isEmpty()) {
            payload.append(",\"scope\":").append(GoJson.encodeString(scope));
        }
        if (!clientId.isEmpty()) {
            payload.append(",\"cid\":").append(GoJson.encodeString(clientId));
        }
        payload.append(",\"exp\":").append(expires.getEpochSecond())
                .append(",\"nbf\":").append(now)
                .append(",\"iat\":").append(now).append('}');
        return sign(secret, payload.toString());
    }

    /** A key of its own for another kind of token, so that such a token never validates as a session, nor the reverse. */
    public byte[] derivedKey(String purpose) {
        return hmac(secret, "HmacSHA256", purpose);
    }

    /** The HS256 token of a JSON object of claims. */
    public static String sign(byte[] key, String claims) {
        String signingInput = HEADER + "." + b64(claims.getBytes(StandardCharsets.UTF_8));
        return signingInput + "." + b64(hmac(key, "HmacSHA256", signingInput));
    }

    /**
     * The claims of an HS256 token as they were signed, null when the token is malformed or its signature is not the key's.
     * The caller checks what they say, the expiry included.
     */
    public static byte[] verified(byte[] key, String token) {
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3) {
            return null;
        }
        try {
            boolean hs256 = GoJson.MAPPER.readTree(b64d(parts[0])).path("alg").asText("").equals("HS256");
            boolean signed = MessageDigest.isEqual(hmac(key, "HmacSHA256", parts[0] + "." + parts[1]), b64d(parts[2]));
            return hs256 && signed ? b64d(parts[1]) : null;
        } catch (IOException | IllegalArgumentException e) {
            return null;
        }
    }

    /** {@code ValidateToken}: null when the token is malformed, badly signed, expired or not yet valid. */
    public Claims validate(String token) {
        if (secret == null) {
            return null;
        }
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3) {
            return null;
        }
        try {
            JsonNode header = GoJson.MAPPER.readTree(b64d(parts[0]));
            String alg = header.path("alg").asText("");
            String mac = switch (alg) {
                case "HS256" -> "HmacSHA256";
                case "HS384" -> "HmacSHA384";
                case "HS512" -> "HmacSHA512";
                default -> null;
            };
            if (mac == null) {
                return null;
            }
            byte[] expected = hmac(secret, mac, parts[0] + "." + parts[1]);
            if (!MessageDigest.isEqual(expected, b64d(parts[2]))) {
                return null;
            }
            JsonNode claims = GoJson.MAPPER.readTree(b64d(parts[1]));
            if (claims == null || !claims.isObject()) {
                return null;
            }
            JsonNode uid = field(claims, "userId");
            int userId = 0;
            if (uid != null && !uid.isNull()) {
                if (!uid.isIntegralNumber() || !uid.canConvertToInt()) {
                    return null;
                }
                userId = uid.intValue();
            }
            Instant now = Instant.now();
            Instant exp = numericDate(claims.get("exp"));
            Instant nbf = numericDate(claims.get("nbf"));
            Instant iat = numericDate(claims.get("iat"));
            if (exp != null && !now.isBefore(exp)) {
                return null;
            }
            if (nbf != null && now.isBefore(nbf)) {
                return null;
            }
            return new Claims(userId, text(field(claims, "email")), text(field(claims, "scope")), text(field(claims, "cid")),
                    exp, iat, nbf);
        } catch (Exception e) {
            return null;
        }
    }

    /** encoding/json matches keys case-insensitively, preferring an exact match. */
    private static JsonNode field(JsonNode obj, String name) {
        JsonNode exact = obj.get(name);
        if (exact != null) {
            return exact;
        }
        var it = obj.fieldNames();
        while (it.hasNext()) {
            String k = it.next();
            if (k.equalsIgnoreCase(name)) {
                return obj.get(k);
            }
        }
        return null;
    }

    private static String text(JsonNode n) {
        if (n == null || n.isNull()) {
            return "";
        }
        if (!n.isTextual()) {
            throw new IllegalArgumentException("not a string");
        }
        return n.asText();
    }

    private static Instant numericDate(JsonNode n) {
        if (n == null || n.isNull()) {
            return null;
        }
        if (!n.isNumber()) {
            throw new IllegalArgumentException("invalid numeric date");
        }
        double v = n.asDouble();
        long seconds = (long) Math.floor(v);
        long nanos = Math.round((v - seconds) * 1e9);
        return Instant.ofEpochSecond(seconds, nanos);
    }

    private static byte[] hmac(byte[] key, String algorithm, String input) {
        try {
            Mac mac = Mac.getInstance(algorithm);
            mac.init(new SecretKeySpec(key, algorithm));
            return mac.doFinal(input.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String b64(byte[] data) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(data);
    }

    private static byte[] b64d(String s) {
        if (s.indexOf('=') >= 0) {
            throw new IllegalArgumentException("padding not allowed");
        }
        return Base64.getUrlDecoder().decode(s);
    }
}
