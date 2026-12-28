package com.tracewayapp.traceway.util;

import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.random.RandomGenerator;
import java.util.random.RandomGeneratorFactory;

/** github.com/google/uuid: {@code Parse} and {@code String}. */
public final class Uuids {
    private static final SecureRandom SECURE = new SecureRandom();
    private static final RandomGeneratorFactory<RandomGenerator> FAST = RandomGeneratorFactory.of("L128X128MixRandom");

    private Uuids() {}

    public static final UUID NIL = new UUID(0, 0);

    public static boolean isNil(UUID id) {
        return id.getMostSignificantBits() == 0 && id.getLeastSignificantBits() == 0;
    }

    /**
     * {@code uuid.Parse}: the canonical 36-character form (any case), {@code {...}}, {@code urn:uuid:...} or 32 hex
     * digits. Null when invalid.
     */
    public static UUID parse(String s) {
        String hex;
        switch (s.length()) {
            case 36 -> hex = dashed(s);
            case 38 -> hex = s.charAt(0) == '{' && s.charAt(37) == '}' ? dashed(s.substring(1, 37)) : null;
            case 45 -> hex = s.regionMatches(true, 0, "urn:uuid:", 0, 9) ? dashed(s.substring(9)) : null;
            case 32 -> hex = s;
            default -> hex = null;
        }
        if (hex == null || hex.length() != 32) {
            return null;
        }
        long hi = 0;
        long lo = 0;
        for (int i = 0; i < 32; i++) {
            int d = Character.digit(hex.charAt(i), 16);
            if (d < 0) {
                return null;
            }
            if (i < 16) {
                hi = (hi << 4) | d;
            } else {
                lo = (lo << 4) | d;
            }
        }
        return new UUID(hi, lo);
    }

    private static String dashed(String s) {
        if (s.length() != 36 || s.charAt(8) != '-' || s.charAt(13) != '-' || s.charAt(18) != '-' || s.charAt(23) != '-') {
            return null;
        }
        return s.substring(0, 8) + s.substring(9, 13) + s.substring(14, 18) + s.substring(19, 23) + s.substring(24);
    }

    /** A random (version 4) UUID, as uuid.New(). */
    public static UUID random() {
        return UUID.randomUUID();
    }

    /**
     * Random UUIDs for the rows of one upload, a tenth of the work of {@link #random()} for each. Only the start is drawn from
     * the secure generator, so one id gives away the others: not for an id that has to stay secret.
     */
    public static Supplier<UUID> forRows() {
        byte[] seed = new byte[32];
        SECURE.nextBytes(seed);
        RandomGenerator random = FAST.create(seed);
        return () -> new UUID(random.nextLong() & ~0xf000L | 0x4000, random.nextLong() >>> 2 | Long.MIN_VALUE);
    }

    /** {@code uuid.NewV7()}: sorts by the time it was made, in milliseconds. */
    public static UUID timeOrdered() {
        UUID random = UUID.randomUUID();
        long high = System.currentTimeMillis() << 16 | 0x7000 | random.getMostSignificantBits() & 0x0fff;
        return new UUID(high, random.getLeastSignificantBits());
    }

    /** The 16 bytes of the id, as Go's {@code uuid.UUID} holds them. */
    public static byte[] bytes(UUID id) {
        return ByteBuffer.allocate(16).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits()).array();
    }

    /** The id of 16 bytes. */
    public static UUID of(byte[] bytes) {
        ByteBuffer id = ByteBuffer.wrap(bytes);
        return new UUID(id.getLong(), id.getLong());
    }

    /** {@code strings.ReplaceAll(uuid.New().String(), "-", "")}: the Go server's project and upload tokens. */
    public static String secureToken() {
        return UUID.randomUUID().toString().replace("-", "");
    }
}
