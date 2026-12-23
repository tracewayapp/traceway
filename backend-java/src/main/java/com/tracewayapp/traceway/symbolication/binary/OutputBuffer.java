package com.tracewayapp.traceway.symbolication.binary;

import java.util.Arrays;

/** The output of a decompressor. It grows with what is really written, never with the size a header claims. */
final class OutputBuffer {
    /** No debug section comes near this, while a small file can be made to unpack to more. */
    private static final int MAX_BYTES = 1 << 30;

    private byte[] bytes;
    private int size;

    OutputBuffer(long expected) {
        bytes = new byte[(int) Math.clamp(expected, 64, 1 << 20)];
    }

    int size() {
        return size;
    }

    private void reserve(int more) throws BinaryException {
        if (more <= bytes.length - size) {
            return;
        }
        long needed = (long) size + more;
        if (needed > MAX_BYTES) {
            throw new BinaryException("section is too large");
        }
        bytes = Arrays.copyOf(bytes, (int) Math.min(MAX_BYTES, Math.max(needed, bytes.length * 2L)));
    }

    void write(int value) throws BinaryException {
        if (size == bytes.length) {
            reserve(1);
        }
        bytes[size++] = (byte) value;
    }

    void write(byte[] source, int from, int count) throws BinaryException {
        reserve(count);
        System.arraycopy(source, from, bytes, size, count);
        size += count;
    }

    void fill(int value, int count) throws BinaryException {
        reserve(count);
        Arrays.fill(bytes, size, size + count, (byte) value);
        size += count;
    }

    /** Repeats what was written {@code distance} bytes ago; the source may run into the copy itself. */
    void repeat(int distance, int count) throws BinaryException {
        reserve(count);
        if (distance >= count) {
            System.arraycopy(bytes, size - distance, bytes, size, count);
        } else {
            for (int i = size; i < size + count; i++) {
                bytes[i] = bytes[i - distance];
            }
        }
        size += count;
    }

    byte[] array() {
        return bytes;
    }

    Bytes toBytes(int length) {
        return Bytes.of(length == bytes.length ? bytes : Arrays.copyOf(bytes, length));
    }
}
