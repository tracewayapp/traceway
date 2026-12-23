package com.tracewayapp.traceway.symbolication.flat;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Writes the little-endian lookup artifacts Go and Java share. */
public final class FlatWriter {
    private byte[] data;
    private ByteBuffer view;

    public FlatWriter(int capacity) {
        use(new byte[Math.max(capacity, 64)], 0);
    }

    private void use(byte[] bytes, int position) {
        data = bytes;
        view = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).position(position);
    }

    private void reserve(int bytes) {
        long needed = (long) view.position() + bytes;
        if (needed > data.length) {
            if (needed > Integer.MAX_VALUE - 8) {
                throw new IllegalArgumentException("symbol artifact is too large");
            }
            int grown = (int) Math.min(Integer.MAX_VALUE - 8, Math.max(needed, data.length * 2L));
            use(Arrays.copyOf(data, grown), view.position());
        }
    }

    public FlatWriter bytes(byte[] bytes) {
        reserve(bytes.length);
        view.put(bytes);
        return this;
    }

    public FlatWriter int32(int value) {
        reserve(Integer.BYTES);
        view.putInt(value);
        return this;
    }

    public FlatWriter int64(long value) {
        reserve(Long.BYTES);
        view.putLong(value);
        return this;
    }

    public FlatWriter magic(String magic) {
        return bytes(magic.getBytes(StandardCharsets.US_ASCII));
    }

    /** The offsets of the strings, one more than there are, and then their bytes. */
    public FlatWriter strings(Strings strings) {
        int offset = 0;
        int32(offset);
        for (byte[] value : strings.encoded) {
            offset = Math.addExact(offset, value.length);
            int32(offset);
        }
        strings.encoded.forEach(this::bytes);
        return this;
    }

    public byte[] toByteArray() {
        return view.position() == data.length ? data : Arrays.copyOf(data, view.position());
    }

    /** A table that keeps each string once. */
    public static final class Strings {
        private final Map<String, Integer> indexes = new HashMap<>();
        private final List<byte[]> encoded = new ArrayList<>();

        /** The index of the string, which is added when it is new. */
        public int intern(String value) {
            Integer known = indexes.putIfAbsent(value, encoded.size());
            if (known != null) {
                return known;
            }
            encoded.add(utf8(value));
            return encoded.size() - 1;
        }

        public int count() {
            return encoded.size();
        }
    }

    /** UTF-8 with U+FFFD for half of a surrogate pair, as Go decodes one. */
    private static byte[] utf8(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isHighSurrogate(c) && i + 1 < value.length() && Character.isLowSurrogate(value.charAt(i + 1))) {
                i++;
            } else if (Character.isSurrogate(c)) {
                return utf8(value.substring(0, i) + '\uFFFD' + value.substring(i + 1));
            }
        }
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
