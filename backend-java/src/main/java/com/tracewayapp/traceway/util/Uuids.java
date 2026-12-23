package com.tracewayapp.traceway.util;

import java.util.UUID;

/** github.com/google/uuid: {@code Parse} and {@code String}. */
public final class Uuids {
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

    /** {@code strings.ReplaceAll(uuid.New().String(), "-", "")}: the Go server's project and upload tokens. */
    public static String secureToken() {
        return UUID.randomUUID().toString().replace("-", "");
    }
}
