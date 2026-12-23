package com.tracewayapp.traceway.symbolication.sourcemap.js;

import java.util.Arrays;

/** The byte ranges of functions, arrow functions and classes, and where the name of each one is. */
final class FunctionRanges {
    private static final int FIELDS = 3;

    private int[] data = new int[256 * FIELDS];
    private int size;

    void add(int start, int end, int name) {
        if (size + FIELDS > data.length) {
            data = Arrays.copyOf(data, data.length * 2);
        }
        data[size] = start;
        data[size + 1] = end;
        data[size + 2] = name;
        size += FIELDS;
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

    /** Forgets the ranges of an abandoned attempt. */
    void truncate(int count) {
        size = count * FIELDS;
    }
}
