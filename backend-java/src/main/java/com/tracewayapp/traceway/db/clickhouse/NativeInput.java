package com.tracewayapp.traceway.db.clickhouse;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;

/** Reads what {@link NativeOutput} wrote. */
final class NativeInput {
    private static final VarHandle LONG = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

    private final byte[] bytes;
    private int at;

    NativeInput(byte[] bytes, int at) {
        this.bytes = bytes;
        this.at = at;
    }

    int at() {
        return at;
    }

    void skip(int count) {
        at += count;
    }

    long littleEndian() {
        long value = (long) LONG.get(bytes, at);
        at += Long.BYTES;
        return value;
    }

    int littleEndian(int size) {
        int value = 0;
        for (int i = 0; i < size; i++) {
            value |= (bytes[at++] & 0xff) << 8 * i;
        }
        return value;
    }

    int length() {
        int value = 0;
        for (int shift = 0; ; shift += 7) {
            byte part = bytes[at++];
            value |= (part & 0x7f) << shift;
            if (part >= 0) {
                return value;
            }
        }
    }
}
