package com.tracewayapp.traceway.symbolication.flat;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.function.IntPredicate;

/** Reads the lookup artifacts {@link FlatWriter} writes, from memory or from a mapped file. */
public final class FlatReader {
    private final ByteBuffer data;

    public FlatReader(ByteBuffer data) {
        this.data = data.duplicate().order(ByteOrder.LITTLE_ENDIAN);
    }

    public int size() {
        return data.limit();
    }

    public boolean hasMagic(String magic, int version, int headerBytes) {
        return size() >= headerBytes && string(0, magic.length()).equals(magic) && int32(4) == version;
    }

    public int int32(long offset) {
        return data.getInt((int) offset);
    }

    public long unsigned(long offset) {
        return Integer.toUnsignedLong(int32(offset));
    }

    public long int64(long offset) {
        return data.getLong((int) offset);
    }

    private String string(int from, int length) {
        byte[] bytes = new byte[length];
        data.get(from, bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    /** The string table at the offset; empty when it does not fit the artifact. */
    public Optional<Strings> strings(long offset, long count) {
        long blob = offset + (count + 1) * Integer.BYTES;
        if (blob > size()) {
            return Optional.empty();
        }
        long end = blob + unsigned(blob - Integer.BYTES);
        return end > size() ? Optional.empty() : Optional.of(new Strings((int) offset, (int) count, (int) end));
    }

    /** A table of strings; {@code end} is where the artifact goes on after it. */
    public final class Strings {
        private final int offset;
        private final int count;
        private final int end;

        private Strings(int offset, int count, int end) {
            this.offset = offset;
            this.count = count;
            this.end = end;
        }

        public int end() {
            return end;
        }

        public Optional<String> get(int index) {
            if (index < 0 || index >= count) {
                return Optional.empty();
            }
            long blob = offset + (count + 1L) * Integer.BYTES;
            long from = unsigned(offset + (long) index * Integer.BYTES);
            long to = unsigned(offset + (index + 1L) * Integer.BYTES);
            return from > to || blob + to > size() ? Optional.empty()
                    : Optional.of(string((int) (blob + from), (int) (to - from)));
        }
    }

    /** Binary search for the first of {@code count} records the condition holds for, or {@code count}. */
    public static int firstWhere(int count, IntPredicate condition) {
        int low = 0;
        int high = count;
        while (low < high) {
            int middle = low + high >>> 1;
            if (condition.test(middle)) {
                high = middle;
            } else {
                low = middle + 1;
            }
        }
        return low;
    }
}
