package com.tracewayapp.traceway.util;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;

/** Name-based UUIDs ({@code uuid.NewSHA1}): the same input always gives the same id. For one thread. */
public final class Uuid5 {
    private final byte[] namespace;
    private final MessageDigest sha1;

    /** For many names in one namespace. */
    public Uuid5(UUID namespace) {
        this.namespace = ByteBuffer.allocate(16).putLong(namespace.getMostSignificantBits())
                .putLong(namespace.getLeastSignificantBits()).array();
        try {
            this.sha1 = MessageDigest.getInstance("SHA-1");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static UUID of(UUID namespace, byte[] name) {
        return new Uuid5(namespace).of(name);
    }

    public UUID of(byte[] name) {
        sha1.update(namespace);
        ByteBuffer hash = ByteBuffer.wrap(sha1.digest(name));
        long high = hash.getLong() & 0xffffffffffff0fffL | 0x5000L;
        long low = hash.getLong() & 0x3fffffffffffffffL | 0x8000000000000000L;
        return new UUID(high, low);
    }
}
