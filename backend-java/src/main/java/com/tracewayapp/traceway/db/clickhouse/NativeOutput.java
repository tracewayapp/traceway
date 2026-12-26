package com.tracewayapp.traceway.db.clickhouse;

import java.util.Arrays;

/** Collects an insert's rows in the Native format. */
final class NativeOutput {
    private byte[] buffer = new byte[4 << 10];
    private int size;

    private void reserve(int more) {
        if (buffer.length - size < more) {
            buffer = Arrays.copyOf(buffer, Math.max(Math.addExact(size, more), buffer.length + (buffer.length >> 1)));
        }
    }

    void littleEndian(long value, int bytes) {
        reserve(bytes);
        for (int i = 0; i < bytes; i++) {
            buffer[size++] = (byte) (value >>> (8 * i));
        }
    }

    void length(int value) {
        reserve(5);
        int left = value;
        while (left >= 0x80) {
            buffer[size++] = (byte) (left | 0x80);
            left >>>= 7;
        }
        buffer[size++] = (byte) left;
    }

    void bytes(byte[] value) {
        reserve(value.length);
        System.arraycopy(value, 0, buffer, size, value.length);
        size += value.length;
    }

    void text(byte[] value) {
        length(value.length);
        bytes(value);
    }

    int size() {
        return size;
    }

    byte[] toByteArray() {
        return Arrays.copyOf(buffer, size);
    }
}
