package com.tracewayapp.traceway.util;

import java.nio.charset.StandardCharsets;

/** Go strings are bytes: their lengths, cuts and searches count bytes, not characters. */
public final class GoBytes {
    private GoBytes() {}

    /** {@code len(s)}. */
    public static int length(String s) {
        return s.getBytes(StandardCharsets.UTF_8).length;
    }

    /** {@code s[:max]} when s is longer. */
    public static String head(String s, int max) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        return b.length <= max ? s : new String(b, 0, max, StandardCharsets.UTF_8);
    }

    /** {@code s[len(s)-max:]} when s is longer. */
    public static String tail(String s, int max) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        return b.length <= max ? s : new String(b, b.length - max, max, StandardCharsets.UTF_8);
    }

    /** {@code bytes.Contains}. */
    public static boolean contains(byte[] data, String text) {
        String needle = new String(text.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
        return new String(data, StandardCharsets.ISO_8859_1).contains(needle);
    }
}
