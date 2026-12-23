package com.tracewayapp.traceway.symbolication.binary;

import java.util.Arrays;

/** A growing list of addresses, without a boxed object for each. */
final class Longs {
    private long[] values = new long[8];
    private int size;

    void add(long value) {
        if (size == values.length) {
            values = Arrays.copyOf(values, Math.max(size * 2, size + 8));
        }
        values[size++] = value;
    }

    int size() {
        return size;
    }

    long get(int i) {
        return values[i];
    }

    /** The different values in ascending order, as unsigned numbers. */
    Longs sortedUnique() {
        for (int i = 0; i < size; i++) {
            values[i] ^= Long.MIN_VALUE;
        }
        Arrays.sort(values, 0, size);
        Longs unique = new Longs();
        for (int i = 0; i < size; i++) {
            if (i == 0 || values[i] != values[i - 1]) {
                unique.add(values[i] ^ Long.MIN_VALUE);
            }
        }
        return unique;
    }
}
