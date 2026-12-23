package com.tracewayapp.traceway.http.multipart;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

/** Looks ahead in a stream without taking the bytes from it. */
final class ByteScanner {
    private final InputStream in;
    private byte[] buffer = new byte[64 << 10];
    private int start;
    private int end;
    private boolean ended;

    ByteScanner(InputStream in) {
        this.in = in;
    }

    /** Buffers at least {@code wanted} bytes, or all that are left, and returns how many there are. */
    int ensure(int wanted) throws IOException {
        while (end - start < wanted && !ended) {
            if (start + wanted > buffer.length) {
                byte[] target = wanted > buffer.length ? new byte[Math.max(wanted, buffer.length * 2)] : buffer;
                System.arraycopy(buffer, start, target, 0, end - start);
                buffer = target;
                end -= start;
                start = 0;
            }
            int read = in.read(buffer, end, buffer.length - end);
            if (read < 0) {
                ended = true;
            } else {
                end += read;
            }
        }
        return end - start;
    }

    byte peek(int index) {
        return buffer[start + index];
    }

    boolean startsWith(int index, byte[] prefix) {
        int from = start + index;
        return from + prefix.length <= end && Arrays.equals(buffer, from, from + prefix.length, prefix, 0, prefix.length);
    }

    /** Where the first match among the buffered bytes begins, -1 for none. */
    int indexOf(byte[] wanted, int from) {
        for (int i = from; i + wanted.length <= end - start; i++) {
            if (buffer[start + i] == wanted[0] && startsWith(i, wanted)) {
                return i;
            }
        }
        return -1;
    }

    int take(byte[] target, int offset, int length) {
        System.arraycopy(buffer, start, target, offset, length);
        start += length;
        return length;
    }

    /** The next line with its newline, or what is left when none follows; null when it is longer than {@code limit} bytes. */
    byte[] line(int limit) throws IOException {
        for (int length = 0; ; length++) {
            if (length == ensure(length + 1)) {
                return take(length);
            }
            if (peek(length) == '\n') {
                return take(length + 1);
            }
            if (length + 1 >= limit) {
                return null;
            }
        }
    }

    private byte[] take(int length) {
        byte[] taken = new byte[length];
        take(taken, 0, length);
        return taken;
    }
}
