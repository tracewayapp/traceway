package com.tracewayapp.traceway.symbolication.binary;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;

/** A part of a file, with the byte order of its numbers. Every access is checked against the part, not the file. */
public final class Bytes {
    private static final VarHandle LITTLE_SHORT = view(short[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle LITTLE_INT = view(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle LITTLE_LONG = view(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle BIG_SHORT = view(short[].class, ByteOrder.BIG_ENDIAN);
    private static final VarHandle BIG_INT = view(int[].class, ByteOrder.BIG_ENDIAN);
    private static final VarHandle BIG_LONG = view(long[].class, ByteOrder.BIG_ENDIAN);

    private final byte[] array;
    private final int offset;
    private final int length;
    private final boolean bigEndian;

    private Bytes(byte[] array, int offset, int length, boolean bigEndian) {
        this.array = array;
        this.offset = offset;
        this.length = length;
        this.bigEndian = bigEndian;
    }

    private static VarHandle view(Class<?> type, ByteOrder order) {
        return MethodHandles.byteArrayViewVarHandle(type, order);
    }

    public static Bytes of(byte[] array) {
        return new Bytes(array, 0, array.length, false);
    }

    public Bytes withOrder(boolean big) {
        return big == bigEndian ? this : new Bytes(array, offset, length, big);
    }

    public int length() {
        return length;
    }

    boolean isBigEndian() {
        return bigEndian;
    }

    public Bytes slice(int from, int size) {
        Objects.checkFromIndexSize(from, size, length);
        return new Bytes(array, offset + from, size, bigEndian);
    }

    /** The bytes from {@code from} on, at most {@code size}; whatever of them the file has. Unsigned. */
    Bytes window(long from, long size) {
        if (from < 0 || from >= length) {
            return new Bytes(array, 0, 0, bigEndian);
        }
        long available = length - from;
        return slice((int) from, (int) (size < 0 ? available : Math.min(size, available)));
    }

    /** The bytes a header points to. */
    Bytes read(long from, long size) throws BinaryException {
        if (size < 0) {
            throw new BinaryException(BinaryException.TRUNCATED);
        }
        Bytes found = window(from, size);
        if (found.length != size) {
            throw new BinaryException(BinaryException.END);
        }
        return found;
    }

    private int at(int index, int size) {
        return offset + Objects.checkFromIndexSize(index, size, length);
    }

    public int uint8(int index) {
        return array[at(index, 1)] & 0xFF;
    }

    public int uint16(int index) {
        return (short) (bigEndian ? BIG_SHORT : LITTLE_SHORT).get(array, at(index, 2)) & 0xFFFF;
    }

    public int int32(int index) {
        int at = at(index, 4);
        return bigEndian ? (int) BIG_INT.get(array, at) : (int) LITTLE_INT.get(array, at);
    }

    public long uint32(int index) {
        return Integer.toUnsignedLong(int32(index));
    }

    public long int64(int index) {
        int at = at(index, 8);
        return bigEndian ? (long) BIG_LONG.get(array, at) : (long) LITTLE_LONG.get(array, at);
    }

    /** An address of 4 or 8 bytes, unsigned. */
    long word(int index, boolean wide) {
        return wide ? int64(index) : uint32(index);
    }

    void putInt32(int index, int value) {
        (bigEndian ? BIG_INT : LITTLE_INT).set(array, at(index, 4), value);
    }

    void putInt64(int index, long value) {
        (bigEndian ? BIG_LONG : LITTLE_LONG).set(array, at(index, 8), value);
    }

    boolean startsWith(String prefix) {
        if (length < prefix.length()) {
            return false;
        }
        for (int i = 0; i < prefix.length(); i++) {
            if (uint8(i) != prefix.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    /** Where the next zero byte is, or -1. */
    public int indexOfZero(int from) {
        for (int i = offset + from; i < offset + length; i++) {
            if (array[i] == 0) {
                return i - offset;
            }
        }
        return -1;
    }

    /** Where the last zero byte is, or -1. A string table has an end for every offset up to here. */
    public int lastIndexOfZero() {
        for (int i = length - 1; i >= 0; i--) {
            if (array[offset + i] == 0) {
                return i;
            }
        }
        return -1;
    }

    public String text(int from, int to) {
        return new String(array, at(from, to - from), to - from, StandardCharsets.UTF_8);
    }

    public byte[] toByteArray() {
        return Arrays.copyOfRange(array, offset, offset + length);
    }

    /** The same bytes in an array of their own, to be changed. */
    Bytes copy() {
        return new Bytes(toByteArray(), 0, length, bigEndian);
    }

    /** The backing array, for decompression loops; this part starts at {@link #arrayOffset}. */
    byte[] array() {
        return array;
    }

    int arrayOffset() {
        return offset;
    }
}
