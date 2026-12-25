package com.tracewayapp.traceway.services.sso;

import java.io.ByteArrayOutputStream;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;

/**
 * The two values the Go server keeps of a sign-in, in the encoding of its {@code encoding/gob}: the id of a session, and the
 * session's {@code map[interface{}]interface{}} with a string of bytes per provider.
 */
final class Gob {
    /** Describes the type of the map. Go sends it ahead of the first value, under the id 64. */
    private static final byte[] MAP_TYPE = HexFormat.of().parseHex("0d7f040102ff8000011001100000");
    /** Ids are written doubled, those that announce a type as odd numbers. */
    private static final int MAP = 2 * 64;
    private static final int STRING = 2 * 6;
    private static final byte[] STRING_NAME = "string".getBytes(StandardCharsets.US_ASCII);

    private Gob() {}

    static byte[] encode(String text) {
        ByteArrayOutputStream value = new ByteArrayOutputStream();
        writeNumber(value, STRING);
        value.write(0);
        writeBlock(value, text.getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeBlock(out, value.toByteArray());
        return out.toByteArray();
    }

    static byte[] encode(Map<String, byte[]> values) {
        ByteArrayOutputStream map = new ByteArrayOutputStream();
        writeNumber(map, MAP);
        map.write(0);
        writeNumber(map, values.size());
        values.forEach((key, value) -> {
            writeInterface(map, key.getBytes(StandardCharsets.UTF_8));
            writeInterface(map, value);
        });
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(MAP_TYPE);
        writeBlock(out, map.toByteArray());
        return out.toByteArray();
    }

    /** @throws IllegalArgumentException for anything but one string */
    static String decodeText(byte[] gob) {
        try {
            ByteBuffer value = readBlock(ByteBuffer.wrap(gob));
            expect(value, STRING);
            expect(value, 0);
            return new String(readBytes(value), StandardCharsets.UTF_8);
        } catch (BufferUnderflowException | IndexOutOfBoundsException e) {
            throw new IllegalArgumentException("the gob value ends early", e);
        }
    }

    /** @throws IllegalArgumentException for anything but a map of strings */
    static Map<String, byte[]> decodeMap(byte[] gob) {
        try {
            ByteBuffer in = ByteBuffer.wrap(gob);
            ByteBuffer map = readBlock(in);
            while (readNumber(map) % 2 != 0) {
                map = readBlock(in);
            }
            expect(map, 0);
            Map<String, byte[]> values = new TreeMap<>();
            for (int left = readNumber(map); left > 0; left--) {
                values.put(new String(readInterface(map), StandardCharsets.UTF_8), readInterface(map));
            }
            return values;
        } catch (BufferUnderflowException | IndexOutOfBoundsException e) {
            throw new IllegalArgumentException("the gob value ends early", e);
        }
    }

    /** A value of a type that is not known ahead comes with the name of its type. */
    private static void writeInterface(ByteArrayOutputStream out, byte[] string) {
        writeBlock(out, STRING_NAME);
        writeNumber(out, STRING);
        ByteArrayOutputStream value = new ByteArrayOutputStream();
        value.write(0);
        writeBlock(value, string);
        writeBlock(out, value.toByteArray());
    }

    private static byte[] readInterface(ByteBuffer in) {
        if (!readBlock(in).equals(ByteBuffer.wrap(STRING_NAME))) {
            throw new IllegalArgumentException("the gob value is no string");
        }
        expect(in, STRING);
        ByteBuffer value = readBlock(in);
        expect(value, 0);
        return readBytes(value);
    }

    private static void writeBlock(ByteArrayOutputStream out, byte[] bytes) {
        writeNumber(out, bytes.length);
        out.writeBytes(bytes);
    }

    private static ByteBuffer readBlock(ByteBuffer in) {
        int length = readNumber(in);
        ByteBuffer block = in.slice(in.position(), length);
        in.position(in.position() + length);
        return block;
    }

    private static byte[] readBytes(ByteBuffer in) {
        ByteBuffer block = readBlock(in);
        byte[] bytes = new byte[block.remaining()];
        block.get(bytes);
        return bytes;
    }

    /** Below 128 a byte, else the negated count of the bytes that follow, the highest first. */
    private static void writeNumber(ByteArrayOutputStream out, int number) {
        if (number < 128) {
            out.write(number);
            return;
        }
        int bytes = (Integer.SIZE - Integer.numberOfLeadingZeros(number) + 7) / 8;
        out.write(-bytes);
        for (int shift = 8 * (bytes - 1); shift >= 0; shift -= 8) {
            out.write(number >>> shift);
        }
    }

    private static int readNumber(ByteBuffer in) {
        int first = in.get();
        if (first >= 0) {
            return first;
        }
        int number = 0;
        for (int left = -first; left > 0; left--) {
            if (number >>> 23 != 0) {
                throw new IllegalArgumentException("the gob value is too long");
            }
            number = number << 8 | in.get() & 0xff;
        }
        return number;
    }

    private static void expect(ByteBuffer in, int number) {
        if (readNumber(in) != number) {
            throw new IllegalArgumentException("the gob value is of another type");
        }
    }
}
