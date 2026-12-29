package com.tracewayapp.traceway.json;

import com.tracewayapp.traceway.util.TextPairs;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.io.JsonStringEncoder;
import tools.jackson.core.io.SerializedString;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.annotation.JsonSerialize;

/** A JSON value that goes into an answer as it is: compact and in UTF-8. */
@JsonSerialize(using = EncodedJson.Serializer.class)
public final class EncodedJson {
    private static final EncodedJson EMPTY_OBJECT = of(RawJson.EMPTY_OBJECT);
    private static final long ONES = 0x0101010101010101L;
    private static final long HIGHS = 0x8080808080808080L;
    private static final VarHandle LONG = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

    private final byte[] text;

    private EncodedJson(byte[] text) {
        this.text = text;
    }

    public static EncodedJson of(RawJson value) {
        return new EncodedJson(RawJson.compact(value.text().isEmpty() ? "null" : value.text()).getBytes(StandardCharsets.UTF_8));
    }

    /** The same object as {@link Json#encode} makes out of a map of them. */
    public static EncodedJson of(TextPairs fields) {
        if (fields.count() == 0) {
            return EMPTY_OBJECT;
        }
        if (!isSorted(fields)) {
            Map<String, String> sorted = new TreeMap<>();
            for (int i = 0; i < fields.count(); i++) {
                sorted.put(fields.key(i), fields.value(i));
            }
            return new EncodedJson(Json.encode(sorted));
        }
        Text text = new Text(fields);
        for (int i = 0; i < fields.count(); i++) {
            text.add(i == 0 ? '{' : ',');
            text.quoted(fields.keyText(i), fields.keyOffset(i), fields.keyLength(i));
            text.add(':');
            text.quoted(fields.valueText(i), fields.valueOffset(i), fields.valueLength(i));
        }
        text.add('}');
        return new EncodedJson(Arrays.copyOf(text.bytes, text.size));
    }

    /** Whether every key is ASCII, where the order of bytes is that of characters, and comes after the one before it. */
    private static boolean isSorted(TextPairs fields) {
        for (int i = 0; i < fields.count(); i++) {
            byte[] key = fields.keyText(i);
            int start = fields.keyOffset(i);
            int end = start + fields.keyLength(i);
            if (!isPlain(key, start, end) || i > 0 && Arrays.compare(fields.keyText(i - 1), fields.keyOffset(i - 1),
                    fields.keyOffset(i - 1) + fields.keyLength(i - 1), key, start, end) >= 0) {
                return false;
            }
        }
        return true;
    }

    /** Whether it is ASCII without anything to escape. */
    private static boolean isPlain(byte[] text, int start, int end) {
        int i = start;
        for (; end - i >= Long.BYTES; i += Long.BYTES) {
            long part = (long) LONG.get(text, i);
            // Each term has the highest bit of a byte that is found; borrows only reach bytes above one that counts anyway.
            long found = part | part - 0x20 * ONES | zeros(part ^ '"' * ONES) | zeros(part ^ '\\' * ONES);
            if ((found & HIGHS) != 0) {
                return false;
            }
        }
        for (; i < end; i++) {
            if (text[i] < 0x20 || text[i] == '"' || text[i] == '\\') {
                return false;
            }
        }
        return true;
    }

    private static long zeros(long bytes) {
        return bytes - ONES & ~bytes;
    }

    private static final class Text {
        private byte[] bytes;
        private int size;

        Text(TextPairs fields) {
            int length = 1;
            for (int i = 0; i < fields.count(); i++) {
                length += fields.keyLength(i) + fields.valueLength(i) + 6;
            }
            bytes = new byte[length];
        }

        private void reserve(int more) {
            if (size + more > bytes.length) {
                bytes = Arrays.copyOf(bytes, Math.max(2 * bytes.length, size + more));
            }
        }

        void add(char sign) {
            reserve(1);
            bytes[size++] = (byte) sign;
        }

        void quoted(byte[] from, int offset, int length) {
            add('"');
            if (isPlain(from, offset, offset + length)) {
                append(from, offset, length);
            } else {
                byte[] escaped = JsonStringEncoder.getInstance()
                        .quoteAsUTF8(new String(from, offset, length, StandardCharsets.UTF_8));
                append(escaped, 0, escaped.length);
            }
            add('"');
        }

        private void append(byte[] from, int offset, int length) {
            reserve(length);
            System.arraycopy(from, offset, bytes, size, length);
            size += length;
        }
    }

    @Override
    public String toString() {
        return new String(text, StandardCharsets.UTF_8);
    }

    /** A string that is in UTF-8 already, which is all that a generator of UTF-8 asks for. */
    private static final class Raw extends SerializedString {
        private static final long serialVersionUID = 1L;

        Raw(byte[] text) {
            super("");
            _unquotedUTF8Ref = text;
        }
    }

    static final class Serializer extends ValueSerializer<EncodedJson> {
        @Override
        public void serialize(EncodedJson value, JsonGenerator out, SerializationContext context) {
            out.writeRawValue(new Raw(value.text));
        }
    }
}
