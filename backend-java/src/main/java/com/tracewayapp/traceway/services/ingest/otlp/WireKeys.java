package com.tracewayapp.traceway.services.ingest.otlp;

import com.tracewayapp.traceway.util.Slice;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** The attribute keys that ingest knows, each with a number, to find by the bytes of a key. */
final class WireKeys {
    static final int OTHER = 0;

    /** By their length. */
    private byte[][][] keys = new byte[32][0][];
    private int[][] numbers = new int[32][0];

    WireKeys with(int number, String... added) {
        for (String key : added) {
            int length = key.length();
            if (length >= keys.length) {
                int size = keys.length;
                keys = Arrays.copyOf(keys, 2 * length);
                numbers = Arrays.copyOf(numbers, 2 * length);
                Arrays.fill(keys, size, keys.length, new byte[0][]);
                Arrays.fill(numbers, size, numbers.length, new int[0]);
            }
            int count = keys[length].length;
            keys[length] = Arrays.copyOf(keys[length], count + 1);
            keys[length][count] = key.getBytes(StandardCharsets.US_ASCII);
            numbers[length] = Arrays.copyOf(numbers[length], count + 1);
            numbers[length][count] = number;
        }
        return this;
    }

    /** {@link #OTHER} for one that is not known. */
    int numberOf(Slice key) {
        int length = key.length();
        if (length >= keys.length) {
            return OTHER;
        }
        byte[][] candidates = keys[length];
        for (int i = 0; i < candidates.length; i++) {
            if (Arrays.equals(candidates[i], 0, length, key.bytes(), key.offset(), key.offset() + length)) {
                return numbers[length][i];
            }
        }
        return OTHER;
    }
}
