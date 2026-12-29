package com.tracewayapp.traceway.db.clickhouse;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Collects values in the Native format. */
final class NativeOutput {
    private static final VarHandle LONG = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final long ONES = 0x0101010101010101L;
    private static final long HIGHS = 0x8080808080808080L;
    private static final int LONGEST_LENGTH = 5;
    private static final byte[] HEX = "0123456789abcdef".getBytes(StandardCharsets.US_ASCII);

    private byte[] buffer;
    private int size;

    NativeOutput() {
        this(4 << 10);
    }

    NativeOutput(int capacity) {
        this.buffer = new byte[capacity];
    }

    private void reserve(int more) {
        if (buffer.length - size < more) {
            buffer = Arrays.copyOf(buffer, Math.max(Math.addExact(size, more), buffer.length * 2));
        }
    }

    void littleEndian(long value, int bytes) {
        reserve(Long.BYTES);
        LONG.set(buffer, size, value);
        size += bytes;
    }

    /** The low {@code bytes} of the first {@code count} values. */
    void littleEndian(int[] values, int count, int bytes) {
        reserve(Math.multiplyExact(count, bytes) + Long.BYTES);
        if (bytes == 1) {
            for (int i = 0; i < count; i++) {
                buffer[size + i] = (byte) values[i];
            }
        } else {
            for (int i = 0; i < count; i++) {
                LONG.set(buffer, size + i * bytes, (long) values[i]);
            }
        }
        size += count * bytes;
    }

    void length(int value) {
        reserve(LONGEST_LENGTH);
        int left = value;
        while (left >= 0x80) {
            buffer[size++] = (byte) (left | 0x80);
            left >>>= 7;
        }
        buffer[size++] = (byte) left;
    }

    void bytes(byte[] value) {
        bytes(value, 0, value.length);
    }

    void bytes(byte[] from, int offset, int length) {
        reserve(length);
        System.arraycopy(from, offset, buffer, size, length);
        size += length;
    }

    void text(byte[] value) {
        text(value, 0, value.length);
    }

    void text(byte[] from, int offset, int length) {
        length(length);
        bytes(from, offset, length);
    }

    /** What stands before the values of a column. */
    void heading(String column, ColumnType type) {
        text(column.getBytes(StandardCharsets.UTF_8));
        text(type.name().getBytes(StandardCharsets.UTF_8));
    }

    /** The text that spells the bytes in hex. */
    void hex(byte[] from, int offset, int length) {
        length(2 * length);
        reserve(2 * length);
        for (int i = offset; i < offset + length; i++) {
            buffer[size++] = HEX[from[i] >> 4 & 0xf];
            buffer[size++] = HEX[from[i] & 0xf];
        }
    }

    /** The text as a string of JSON, with the escapes of {@link com.tracewayapp.traceway.json.ComparedJson}. */
    void quoted(byte[] from, int offset, int length) {
        reserve(length + 2);
        buffer[size++] = '"';
        if (isPlain(from, offset, offset + length)) {
            bytes(from, offset, length);
        } else {
            for (int i = offset; i < offset + length; i++) {
                escaped(from, i, offset + length);
            }
        }
        reserve(1);
        buffer[size++] = '"';
    }

    /** False when there may be something to escape, which is a sign, a control character or the start of U+2028 and U+2029. */
    private static boolean isPlain(byte[] from, int start, int end) {
        int i = start;
        for (; end - i >= Long.BYTES; i += Long.BYTES) {
            long text = (long) LONG.get(from, i);
            // Each term has the highest bit of a byte that is 0; borrows only reach bytes above one that counts anyway.
            long found = (text - 0x20 * ONES) & ~text | zeros(text ^ '"' * ONES) | zeros(text ^ '\\' * ONES)
                    | zeros(text ^ '<' * ONES) | zeros(text ^ '>' * ONES) | zeros(text ^ '&' * ONES) | zeros(text ^ 0xe2 * ONES);
            if ((found & HIGHS) != 0) {
                return false;
            }
        }
        for (; i < end; i++) {
            int each = from[i];
            if (each >= 0 && each < 0x20 || each == '"' || each == '\\' || each == '<' || each == '>' || each == '&'
                    || each == (byte) 0xe2) {
                return false;
            }
        }
        return true;
    }

    private static long zeros(long bytes) {
        return bytes - ONES & ~bytes;
    }

    private void escaped(byte[] from, int at, int end) {
        reserve(6);
        byte each = from[at];
        switch (each) {
            case '"', '\\' -> {
                buffer[size++] = '\\';
                buffer[size++] = each;
            }
            case '\n' -> escape('n');
            case '\r' -> escape('r');
            case '\t' -> escape('t');
            case '\b' -> escape('b');
            case '\f' -> escape('f');
            case '<', '>', '&' -> escape(each);
            default -> {
                if (each >= 0 && each < 0x20) {
                    escape(each);
                } else if (isLineSeparator(from, at, end)) {
                    escape(0x2000 | from[at + 2] & 0x3f);
                } else if (!isLineSeparator(from, at - 1, end) && !isLineSeparator(from, at - 2, end)) {
                    buffer[size++] = each;
                }
            }
        }
    }

    /** U+2028 or U+2029, which are e2 80 a8 and e2 80 a9. */
    private static boolean isLineSeparator(byte[] from, int at, int end) {
        return at >= 0 && at + 2 < end && from[at] == (byte) 0xe2 && from[at + 1] == (byte) 0x80 && (from[at + 2] & 0xfe) == 0xa8;
    }

    private void escape(char letter) {
        buffer[size++] = '\\';
        buffer[size++] = (byte) letter;
    }

    private void escape(int character) {
        escape('u');
        for (int shift = 12; shift >= 0; shift -= 4) {
            buffer[size++] = HEX[character >> shift & 0xf];
        }
    }

    void append(NativeOutput other) {
        bytes(other.buffer, 0, other.size);
    }

    /** Writes what stands from {@code start} on several times more. */
    void repeat(int start, int times) {
        int length = size - start;
        reserve(Math.multiplyExact(length, times));
        for (int i = 0; i < times; i++) {
            System.arraycopy(buffer, start, buffer, size, length);
            size += length;
        }
    }

    int size() {
        return size;
    }

    void clear() {
        size = 0;
    }

    /** What was written, in the buffer itself. */
    ByteBuffer written() {
        return ByteBuffer.wrap(buffer, 0, size);
    }

    byte[] toByteArray() {
        return size == buffer.length ? buffer : Arrays.copyOf(buffer, size);
    }
}
