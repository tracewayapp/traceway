package com.tracewayapp.traceway.services.profiling.pprof;

import java.nio.charset.StandardCharsets;
import java.util.function.LongConsumer;

/**
 * Walks the fields of one protobuf message as google/pprof's own decoder does. What it refuses decides whether an upload is
 * tried as one of the older formats, so it is not left to the protobuf library, which is stricter in some places and more
 * lenient in others.
 */
final class WireReader {
    /** Not a protobuf profile. */
    static final class WireException extends Exception {
        WireException(String message) {
            super(message);
        }
    }

    private static final int VARINT = 0;
    private static final int FIXED64 = 1;
    private static final int BYTES = 2;
    private static final int FIXED32 = 5;

    private final byte[] data;
    private int position;
    private final int end;
    private long field;
    private int type;
    private long value;
    private int bytesStart;

    WireReader(byte[] data) {
        this(data, 0, data.length);
    }

    private WireReader(byte[] data, int start, int end) {
        this.data = data;
        this.position = start;
        this.end = end;
    }

    /** Reads the next field; false at the end of the message. */
    boolean next() throws WireException {
        if (position >= end) {
            return false;
        }
        long tag = varint();
        field = tag >>> 3;
        type = (int) (tag & 7);
        switch (type) {
            case VARINT -> value = varint();
            case FIXED64 -> skip(8);
            case FIXED32 -> skip(4);
            case BYTES -> {
                long length = varint();
                bytesStart = position;
                skip(length);
            }
            default -> throw new WireException("unknown wire type: " + type);
        }
        return true;
    }

    /** The field's number, or 0 for one no pprof message has. */
    int field() {
        return field > Integer.MAX_VALUE ? 0 : (int) field;
    }

    long number() throws WireException {
        expect(VARINT);
        return value;
    }

    /** A repeated number, packed or one at a time. */
    void numbers(LongConsumer each) throws WireException {
        if (type != BYTES) {
            each.accept(number());
            return;
        }
        WireReader packed = message();
        while (packed.position < packed.end) {
            each.accept(packed.varint());
        }
    }

    String text() throws WireException {
        expect(BYTES);
        return new String(data, bytesStart, position - bytesStart, StandardCharsets.UTF_8);
    }

    WireReader message() throws WireException {
        expect(BYTES);
        return new WireReader(data, bytesStart, position);
    }

    private void expect(int expected) throws WireException {
        if (type != expected) {
            throw new WireException("type mismatch");
        }
    }

    private void skip(long length) throws WireException {
        if (Long.compareUnsigned(length, end - position) > 0) {
            throw new WireException("too much data");
        }
        position += (int) length;
    }

    private long varint() throws WireException {
        long result = 0;
        for (int i = 0; i < 10 && position < end; i++) {
            byte next = data[position++];
            result |= (long) (next & 0x7f) << (7 * i);
            if (next >= 0) {
                return result;
            }
        }
        throw new WireException("bad varint");
    }
}
