package com.tracewayapp.traceway.symbolicator.sourcemap.js;

import java.util.Arrays;

/** The byte ranges of functions, arrow functions and classes, and where the name of each one is. */
final class FunctionRanges {
    static final int NONE = -1;
    private static final int FIELDS = 3;

    private int[] data = new int[256 * FIELDS];
    private int size;

    /** @return the number of the range */
    int add(int start, int end, int name) {
        if (size + FIELDS > data.length) {
            data = Arrays.copyOf(data, data.length * 2);
        }
        data[size] = start;
        data[size + 1] = end;
        data[size + 2] = name;
        size += FIELDS;
        return count() - 1;
    }

    int count() {
        return size / FIELDS;
    }

    int start(int i) {
        return data[i * FIELDS];
    }

    int end(int i) {
        return data[i * FIELDS + 1];
    }

    int name(int i) {
        return data[i * FIELDS + 2];
    }

    void endAt(int i, int end) {
        data[i * FIELDS + 1] = end;
    }

    void nameAt(int i, int name) {
        data[i * FIELDS + 2] = name;
    }

    /** The same ranges by their start; those that start together stay in order. */
    FunctionRanges sorted() {
        long[] order = new long[count()];
        for (int i = 0; i < order.length; i++) {
            order[i] = (long) start(i) << 32 | i;
        }
        Arrays.sort(order);
        FunctionRanges sorted = new FunctionRanges();
        for (long entry : order) {
            int i = (int) entry;
            sorted.add(start(i), end(i), name(i));
        }
        return sorted;
    }
}
