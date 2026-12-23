package com.tracewayapp.traceway.symbolication.sourcemap;

import com.tracewayapp.traceway.util.GoQuote;

import java.util.Arrays;

/** Base64 variable-length quantities, the encoding of the {@code mappings} of a source map. */
final class Vlq {
    private static final String ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    private static final byte[] DIGITS = digits();
    private static final int MAX_SHIFT = 58;

    private Vlq() {}

    private static byte[] digits() {
        byte[] digits = new byte[128];
        Arrays.fill(digits, (byte) -1);
        for (int i = 0; i < ALPHABET.length(); i++) {
            digits[ALPHABET.charAt(i)] = (byte) i;
        }
        return digits;
    }

    /**
     * Decodes the numbers in {@code text[from, to)}. Numbers past the length of {@code out} are checked and dropped.
     *
     * @return how many numbers there are, at most the length of {@code out}
     */
    static int decode(String text, int from, int to, long[] out) throws SourceMapException {
        int count = 0;
        long value = 0;
        int shift = 0;
        for (int i = from; i < to; i++) {
            char c = text.charAt(i);
            int digit = c < 128 ? DIGITS[c] : -1;
            if (digit < 0) {
                throw invalid("invalid character in segment ", text, from, to);
            }
            if (shift > MAX_SHIFT) {
                throw invalid("overflow in segment ", text, from, to);
            }
            value |= (digit & 31L) << shift;
            if ((digit & 32) != 0) {
                shift += 5;
                continue;
            }
            if (count < out.length) {
                long magnitude = value >>> 1;
                out[count++] = (value & 1) != 0 ? -magnitude : magnitude;
            }
            value = 0;
            shift = 0;
        }
        if (shift != 0) {
            throw invalid("truncated segment ", text, from, to);
        }
        return count;
    }

    private static SourceMapException invalid(String what, String text, int from, int to) {
        return new SourceMapException("vlq: " + what + GoQuote.quote(text.substring(from, Math.min(to, from + 64))));
    }
}
