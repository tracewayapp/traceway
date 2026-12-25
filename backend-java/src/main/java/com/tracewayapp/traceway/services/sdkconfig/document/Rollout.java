package com.tracewayapp.traceway.services.sdkconfig.document;

import com.tracewayapp.traceway.json.OmitEmpty;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Limits a rule to a share of the clients its conditions match. The bucket is a hash of the rule id and the client, or the
 * attribute named by {@code by}, so a client that is in stays in while the percentage does not drop.
 */
public record Rollout(double percent, @OmitEmpty String by) {
    /** Buckets by the OpAMP instance uid, which is stable per browser profile. */
    private static final String BY_INSTANCE = "instance";
    private static final int BUCKETS = 10_000;

    boolean includes(Map<String, String> attributes, byte[] instanceUid, String salt) {
        byte[] subject = instanceUid;
        if (!by.isEmpty() && !by.equals(BY_INSTANCE)) {
            String value = attributes.getOrDefault(by, "");
            if (value.isEmpty()) {
                return false;
            }
            subject = value.getBytes(StandardCharsets.UTF_8);
        }
        return bucket(salt, subject) < (long) (percent * 100);
    }

    private static long bucket(String salt, byte[] subject) {
        byte[] hash = RenderedSettings.sha256(salt.getBytes(StandardCharsets.UTF_8), new byte[1], subject);
        return Integer.toUnsignedLong(ByteBuffer.wrap(hash).getInt()) % BUCKETS;
    }
}
