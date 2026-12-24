package com.tracewayapp.traceway.sdkconfig.document;

import com.tracewayapp.traceway.json.ComparedJson;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * The bytes a client receives and their SHA-256, the OpAMP {@code config_hash}: a client that reports the hash has applied
 * the document and is not sent it again.
 */
public record RenderedSettings(byte[] body, byte[] hash) {
    public static RenderedSettings of(Settings settings) {
        byte[] body = ComparedJson.text(settings).getBytes(StandardCharsets.UTF_8);
        return new RenderedSettings(body, sha256(body));
    }

    public String hexHash() {
        return HexFormat.of().formatHex(hash);
    }

    public static byte[] sha256(byte[]... parts) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (byte[] part : parts) {
                digest.update(part);
            }
            return digest.digest();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
