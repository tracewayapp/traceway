package com.tracewayapp.traceway.symbolication.binary;

/** Reads a part of a debug section from front to back. */
final class DwarfCursor {
    private static final long RESERVED_LENGTHS = 0xFFFFFFF0L;
    private static final long WIDE_LENGTH = 0xFFFFFFFFL;

    private final Bytes data;
    private final String section;
    private final long origin;
    private int at;

    /** @param origin the offset errors are reported relative to */
    DwarfCursor(Bytes data, String section, long origin) {
        this.data = data;
        this.section = section;
        this.origin = origin;
    }

    static BinaryException error(String section, long offset, String message) {
        return new BinaryException("decoding dwarf section " + section + " at offset 0x"
                + Long.toHexString(offset & 0xFFFFFFFFL) + ": " + message);
    }

    BinaryException error(String message) {
        return error(section, origin + at, message);
    }

    private BinaryException underflow() {
        return error("underflow");
    }

    int position() {
        return at;
    }

    void moveTo(int position) {
        at = position;
    }

    int remaining() {
        return data.length() - at;
    }

    /** @param count unsigned */
    int skip(long count) throws BinaryException {
        if (count < 0 || count > data.length() - at) {
            throw underflow();
        }
        at += (int) count;
        return at - (int) count;
    }

    int uint8() throws BinaryException {
        if (at >= data.length()) {
            throw underflow();
        }
        return data.uint8(at++);
    }

    int uint16() throws BinaryException {
        return data.uint16(skip(2));
    }

    int uint24() throws BinaryException {
        int from = skip(3);
        return data.isBigEndian() ? data.uint8(from) << 16 | data.uint16(from + 1)
                : data.uint16(from) | data.uint8(from + 2) << 16;
    }

    long uint32() throws BinaryException {
        return data.uint32(skip(4));
    }

    long int64() throws BinaryException {
        return data.int64(skip(8));
    }

    /** An offset into another section. */
    long offset(boolean wide) throws BinaryException {
        return wide ? int64() : uint32();
    }

    long address(int size) throws BinaryException {
        return switch (size) {
            case 1 -> uint8();
            case 2 -> uint16();
            case 4 -> uint32();
            case 8 -> int64();
            default -> throw error("unknown address size");
        };
    }

    /** An unsigned number of seven bits per byte; bits past 64 are dropped. */
    long varint() throws BinaryException {
        int start = at;
        long value = 0;
        for (int i = at; i < data.length(); i++) {
            int next = data.uint8(i);
            int shift = 7 * Math.min(i - start, 10);
            value |= shift < 64 ? (next & 0x7FL) << shift : 0;
            if (next < 0x80) {
                at = i + 1;
                return value;
            }
        }
        throw underflow();
    }

    long signedVarint() throws BinaryException {
        int start = at;
        long value = varint();
        int bits = 7 * Math.min(at - start, 10);
        return bits < 64 ? value << 64 - bits >> 64 - bits : value;
    }

    /** Moves past a text. @return where it starts */
    int skipText() throws BinaryException {
        int end = data.indexOfZero(at);
        if (end < 0) {
            throw underflow();
        }
        int start = at;
        at = end + 1;
        return start;
    }

    String text() throws BinaryException {
        int start = skipText();
        return data.text(start, at - 1);
    }

    /** The length of a unit and whether its offsets take 8 bytes. Offsets are 32 bits wide here, as they are in Go. */
    record Length(long bytes, boolean wide) {}

    Length unitLength() throws BinaryException {
        long length = uint32();
        if (length == WIDE_LENGTH) {
            return new Length(int64() & 0xFFFFFFFFL, true);
        }
        if (length >= RESERVED_LENGTHS) {
            throw error("unit length has reserved value");
        }
        return new Length(length, false);
    }
}
