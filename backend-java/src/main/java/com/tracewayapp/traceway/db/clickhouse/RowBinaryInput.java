package com.tracewayapp.traceway.db.clickhouse;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;

/** Reads the primitives of the RowBinary format. */
final class RowBinaryInput {
    private final InputStream source;
    private final byte[] buffer = new byte[64 << 10];
    private int at;
    private int end;

    RowBinaryInput(InputStream source) {
        this.source = source;
    }

    boolean atEnd() throws IOException {
        return at == end && !fill();
    }

    private boolean fill() throws IOException {
        at = 0;
        end = Math.max(source.read(buffer), 0);
        return end > 0;
    }

    private int next() throws IOException {
        if (at == end && !fill()) {
            throw new EOFException("the ClickHouse answer ended inside a row");
        }
        return buffer[at++] & 0xff;
    }

    long littleEndian(int size) throws IOException {
        long value = 0;
        for (int i = 0; i < size; i++) {
            value |= (long) next() << (8 * i);
        }
        return value;
    }

    int length() throws IOException {
        long value = 0;
        for (int shift = 0; ; shift += 7) {
            int part = next();
            value |= (long) (part & 0x7f) << shift;
            if (part < 0x80) {
                return Math.toIntExact(value);
            }
        }
    }

    byte[] bytes(int size) throws IOException {
        byte[] value = new byte[size];
        int copied = 0;
        while (copied < size) {
            if (at == end && !fill()) {
                throw new EOFException("the ClickHouse answer ended inside a value");
            }
            int part = Math.min(size - copied, end - at);
            System.arraycopy(buffer, at, value, copied, part);
            at += part;
            copied += part;
        }
        return value;
    }
}
