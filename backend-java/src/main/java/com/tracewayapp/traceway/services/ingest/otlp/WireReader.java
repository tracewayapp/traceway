package com.tracewayapp.traceway.services.ingest.otlp;

import com.google.protobuf.UnsafeByteOperations;
import com.tracewayapp.traceway.util.Slice;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;

/**
 * Reads protobuf messages in place. It knows what encoders write. Whatever else a message may have, valid or not, is an
 * {@link UnusualException}: the protobuf library then reads the export, and says what is wrong with it.
 */
final class WireReader {
    static final int VARINT = 0;
    static final int FIXED64 = 1;
    static final int LENGTH = 2;
    static final int FIXED32 = 5;

    private static final VarHandle LONG = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle INT = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final long NOT_ASCII = 0x8080808080808080L;

    static final class UnusualException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private static final UnusualException INSTANCE = new UnusualException();

        private UnusualException() {
            super("not read in place", null, false, false);
        }
    }

    private final byte[] bytes;
    private int position;
    private int end;
    private int lastTag;

    WireReader(byte[] bytes) {
        this.bytes = bytes;
        this.end = bytes.length;
    }

    static UnusualException unusual() {
        return UnusualException.INSTANCE;
    }

    byte[] bytes() {
        return bytes;
    }

    int position() {
        return position;
    }

    /** Whether the message that is read has another field. */
    boolean hasMore() {
        return position < end;
    }

    /** The number of the next field, times eight, and the type it is encoded as. */
    int tag() {
        int tag = next();
        if (tag < 0) {
            int second = next();
            if (second <= 0) {
                throw unusual();
            }
            tag = tag & 0x7f | second << 7;
        }
        lastTag = tag;
        return tag;
    }

    int lastTag() {
        return lastTag;
    }

    private byte next() {
        if (position == end) {
            throw unusual();
        }
        return bytes[position++];
    }

    /** Encoders write no more bytes than the number needs. */
    long varint() {
        byte first = next();
        if (first >= 0) {
            return first;
        }
        long value = first & 0x7f;
        for (int shift = 7; shift < 64; shift += 7) {
            byte each = next();
            value |= (long) (each & 0x7f) << shift;
            if (each == 0 || each > 1 && shift == 63) {
                break;
            }
            if (each > 0) {
                return value;
            }
        }
        throw unusual();
    }

    long fixed64() {
        int start = position;
        skip(Long.BYTES);
        return (long) LONG.get(bytes, start);
    }

    int fixed32() {
        int start = position;
        skip(Integer.BYTES);
        return (int) INT.get(bytes, start);
    }

    /** The length of what follows, which is within the message. */
    int length() {
        long length = varint();
        if (length < 0 || length > end - position) {
            throw unusual();
        }
        return (int) length;
    }

    void skip(int count) {
        if (end - position < count) {
            throw unusual();
        }
        position += count;
    }

    /** Goes into the message that follows, until {@link #leave} gets what this returns. */
    int enter() {
        int length = length();
        int outer = end;
        end = position + length;
        return outer;
    }

    void leave(int outer) {
        end = outer;
    }

    /** Goes into the message at {@code start}, until {@link #leave} gets what this returns. */
    int enter(int start, int length) {
        int outer = end;
        position = start;
        end = start + length;
        return outer;
    }

    /** Goes on at a position of the message that is read. */
    void goTo(int newPosition) {
        position = newPosition;
    }

    void bytes(Slice target) {
        int length = length();
        target.set(bytes, position, length);
        position += length;
    }

    /** An id of {@code size} bytes. Nothing for one that has another size or is all zeros, which means that there is none. */
    void id(Slice target, int size) {
        bytes(target);
        long bits = 0;
        for (int i = target.offset(); i < target.offset() + target.length(); i++) {
            bits |= bytes[i];
        }
        if (target.length() != size || bits == 0) {
            target.clear();
        }
    }

    /** A number that is not negative and fits an int, as all do that have a meaning. */
    int count() {
        long value = varint();
        if (value < 0 || value > Integer.MAX_VALUE) {
            throw unusual();
        }
        return (int) value;
    }

    /** The eight bytes at an offset, the first of them the lowest. */
    static long bits(byte[] bytes, int offset) {
        return (long) LONG.get(bytes, offset);
    }

    void text(Slice target) {
        bytes(target);
        checkText(target.offset(), target.length());
    }

    /** A text has to be UTF-8, which the store takes unseen. */
    void checkText(int offset, int length) {
        if (!isAscii(offset, length) && !UnsafeByteOperations.unsafeWrap(bytes, offset, length).isValidUtf8()) {
            throw unusual();
        }
    }

    private boolean isAscii(int offset, int length) {
        int last = offset + length;
        int i = offset;
        long all = 0;
        for (; last - i >= Long.BYTES; i += Long.BYTES) {
            all |= (long) LONG.get(bytes, i);
        }
        for (; i < last; i++) {
            all |= bytes[i];
        }
        return (all & NOT_ASCII) == 0;
    }
}
