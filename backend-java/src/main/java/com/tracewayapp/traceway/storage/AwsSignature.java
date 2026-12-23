package com.tracewayapp.traceway.storage;

import com.tracewayapp.traceway.http.Headers;
import com.tracewayapp.traceway.net.HttpClient;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.TreeMap;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** AWS Signature Version 4 in the Authorization header, for S3. */
final class AwsSignature {
    private AwsSignature() {}

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    /** Adds the signature headers to a request whose URL has no query and a path that is already encoded. */
    static void sign(HttpClient.Request request, AwsCredentials.Key key, String region, Instant now) {
        String stamp = STAMP.format(now);
        String scope = stamp.substring(0, 8) + "/" + region + "/s3/aws4_request";
        String payload = hex(sha256(request.body()));
        Headers headers = request.headers();
        headers.set("X-Amz-Date", stamp);
        headers.set("X-Amz-Content-Sha256", payload);
        if (!key.token().isEmpty()) {
            headers.set("X-Amz-Security-Token", key.token());
        }

        TreeMap<String, String> signed = new TreeMap<>();
        signed.put("host", request.url().host());
        headers.asMap().forEach((name, values) -> signed.put(name.toLowerCase(java.util.Locale.ROOT), values.getFirst().trim()));
        StringBuilder canonical = new StringBuilder(request.method()).append('\n')
                .append(request.url().requestUri()).append("\n\n");
        signed.forEach((name, value) -> canonical.append(name).append(':').append(value).append('\n'));
        String names = String.join(";", signed.keySet());
        canonical.append('\n').append(names).append('\n').append(payload);

        String toSign = "AWS4-HMAC-SHA256\n" + stamp + "\n" + scope + "\n" + hex(sha256(bytes(canonical.toString())));
        byte[] secret = bytes("AWS4" + key.secret());
        for (String part : scope.split("/")) {
            secret = hmac(secret, part);
        }
        headers.set("Authorization", "AWS4-HMAC-SHA256 Credential=" + key.id() + "/" + scope + ", SignedHeaders=" + names
                + ", Signature=" + hex(hmac(secret, toSign)));
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String hex(byte[] b) {
        return HexFormat.of().formatHex(b);
    }

    private static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] hmac(byte[] key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(bytes(data));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
