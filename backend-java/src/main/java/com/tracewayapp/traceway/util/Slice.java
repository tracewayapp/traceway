package com.tracewayapp.traceway.util;

import java.nio.charset.StandardCharsets;

/** A piece of a byte array, mostly of a document that is read in place. It is pointed at another one for each value. */
public final class Slice {
    private static final byte[] EMPTY = {};

    private byte[] bytes = EMPTY;
    private int offset;
    private int length;

    public void set(byte[] newBytes, int newOffset, int newLength) {
        this.bytes = newBytes;
        this.offset = newOffset;
        this.length = newLength;
    }

    public void set(Slice other) {
        set(other.bytes, other.offset, other.length);
    }

    public void set(String text) {
        byte[] encoded = text.getBytes(StandardCharsets.UTF_8);
        set(encoded, 0, encoded.length);
    }

    public void clear() {
        set(EMPTY, 0, 0);
    }

    public byte[] bytes() {
        return bytes;
    }

    public int offset() {
        return offset;
    }

    public int length() {
        return length;
    }

    @Override
    public String toString() {
        return new String(bytes, offset, length, StandardCharsets.UTF_8);
    }
}
