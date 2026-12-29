package com.tracewayapp.traceway.util;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class Lz4Test {
    @BeforeAll
    static void needsTheLibrary() {
        assumeTrue(Lz4.isAvailable());
    }

    private static byte[] text(int size) {
        return "a log of the server 17, ".repeat(size / 24 + 1).substring(0, size).getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] noise(int size) {
        byte[] noise = new byte[size];
        new Random(size).nextBytes(noise);
        return noise;
    }

    /** Follows the description of the frame format. */
    private static byte[] read(ByteBuffer frame) {
        frame.order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(0x184d2204, frame.getInt());
        assertEquals(0x51_60_60, frame.get() | frame.get() << 8 | (frame.get() & 0xff) << 16);
        ByteArrayOutputStream content = new ByteArrayOutputStream();
        for (int size = frame.getInt(); size != 0; size = frame.getInt()) {
            byte[] block = new byte[size & Integer.MAX_VALUE];
            frame.get(block);
            content.writeBytes(size < 0 ? block : content(block));
        }
        assertEquals(0, frame.remaining());
        return content.toByteArray();
    }

    /** Pairs of literals and a match with what came before. */
    private static byte[] content(byte[] block) {
        ByteBuffer in = ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN);
        byte[] content = new byte[1 << 20];
        int size = 0;
        while (true) {
            int token = in.get() & 0xff;
            int literals = length(in, token >> 4);
            in.get(content, size, literals);
            size += literals;
            if (!in.hasRemaining()) {
                return Arrays.copyOf(content, size);
            }
            int distance = in.getShort() & 0xffff;
            for (int left = length(in, token & 15) + 4; left > 0; left--, size++) {
                content[size] = content[size - distance];
            }
        }
    }

    private static int length(ByteBuffer in, int start) {
        int length = start;
        if (start == 15) {
            int more;
            do {
                more = in.get() & 0xff;
                length += more;
            } while (more == 255);
        }
        return length;
    }

    @Test
    void writesFramesWithTheContentOfAllParts() throws IOException {
        for (List<byte[]> parts : List.of(List.of(text(1)), List.of(text(5000)), List.of(noise(5000)), List.of(text(3 << 20)),
                List.of(noise((1 << 20) + 1)), List.of(text(100), noise(70_000), text((1 << 20) + 5), noise(1)))) {
            ByteBuffer joined = ByteBuffer.allocate(parts.stream().mapToInt(part -> part.length).sum());
            parts.forEach(joined::put);
            ByteBuffer frame = Lz4.frame(parts.stream().map(ByteBuffer::wrap).toList());
            byte[] bytes = Arrays.copyOf(frame.array(), frame.limit());
            assertArrayEquals(joined.array(), read(frame));
            assertArrayEquals(joined.array(), Lz4.reader(new ByteArrayInputStream(bytes)).readAllBytes());
        }
    }

    /** Whatever the sizes of what arrives and what is asked for. */
    @Test
    void readsAFrameInPieces() throws IOException {
        byte[] content = new byte[300_000];
        System.arraycopy(text(200_000), 0, content, 0, 200_000);
        System.arraycopy(noise(100_000), 0, content, 200_000, 100_000);
        ByteBuffer frame = Lz4.frame(List.of(ByteBuffer.wrap(content)));
        for (int piece : new int[] {1, 7, 1000, 16_384, 70_000}) {
            InputStream arriving = new FilterInputStream(new ByteArrayInputStream(frame.array(), 0, frame.limit())) {
                @Override
                public int read(byte[] into, int from, int size) throws IOException {
                    return super.read(into, from, Math.min(size, piece));
                }
            };
            ByteArrayOutputStream read = new ByteArrayOutputStream();
            try (InputStream in = Lz4.reader(arriving)) {
                byte[] part = new byte[piece];
                for (int count = in.read(part); count >= 0; count = in.read(part)) {
                    read.write(part, 0, count);
                }
            }
            assertArrayEquals(content, read.toByteArray());
        }
    }

    @Test
    void refusesFramesThatAreBrokenOrEndEarly() throws IOException {
        ByteBuffer frame = Lz4.frame(List.of(ByteBuffer.wrap(text(5000))));
        assertThrows(EOFException.class, () -> Lz4.reader(new ByteArrayInputStream(frame.array(), 0, frame.limit() - 4))
                .readAllBytes());
        assertThrows(IOException.class, () -> Lz4.reader(new ByteArrayInputStream(noise(100))).readAllBytes());
        assertEquals(-1, Lz4.reader(new ByteArrayInputStream(new byte[0])).read());
    }

    @Test
    void makesTextSmaller() {
        assertTrue(Lz4.frame(List.of(ByteBuffer.wrap(text(100_000)))).remaining() < 2000);
    }
}
