package com.tracewayapp.traceway.util;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Random;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WholeGzipTest {
    private final Random random = new Random(1);

    private byte[] text(int size) {
        byte[] text = new byte[size];
        for (int i = 0; i < size; i++) {
            text[i] = (byte) ('a' + random.nextInt(4));
        }
        return text;
    }

    private static byte[] gzip(byte[] text) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
            gzip.write(text);
        }
        return out.toByteArray();
    }

    @Test
    void readsAndWritesGzip() throws IOException {
        for (int size : new int[] {1, 2, 7, 1000, 32_768, 100_000, 3_000_000}) {
            byte[] text = text(size);
            byte[] gzip = gzip(text);
            assertArrayEquals(text, WholeGzip.decompress(gzip, size), size + " bytes");
            byte[] inflated = new byte[size];
            assertTrue(WholeGzip.inflate(gzip, inflated));
            assertArrayEquals(text, inflated, size + " bytes with zlib");
            assertArrayEquals(text, gunzip(WholeGzip.compress(ByteBuffer.wrap(text))));
            assertArrayEquals(text, gunzip(WholeGzip.deflate(ByteBuffer.wrap(text))));
        }
    }

    @Test
    void writesWhatCannotBeCompressed() throws IOException {
        byte[] noise = new byte[100_000];
        random.nextBytes(noise);
        ByteBuffer part = ByteBuffer.wrap(noise, 100, 90_000).slice();
        byte[] wanted = Arrays.copyOfRange(noise, 100, 90_100);
        assertArrayEquals(wanted, gunzip(WholeGzip.deflate(part.duplicate())));
        assertArrayEquals(wanted, gunzip(WholeGzip.compress(part)));
        assertEquals(0, part.remaining());
    }

    private static byte[] gunzip(ByteBuffer gzip) throws IOException {
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(gzip.array(), 0, gzip.limit()))) {
            return in.readAllBytes();
        }
    }

    @Test
    void leavesTheRestToTheReader() throws IOException {
        byte[] text = text(5000);
        byte[] gzip = gzip(text);
        assertNull(WholeGzip.decompress(gzip, text.length - 1), "over the limit");
        assertNull(WholeGzip.decompress(gzip(new byte[0]), 10), "nothing");
        assertNull(WholeGzip.decompress(Arrays.copyOf(gzip, gzip.length - 1), 10_000), "cut off");
        byte[] two = Arrays.copyOf(gzip, 2 * gzip.length);
        System.arraycopy(gzip, 0, two, gzip.length, gzip.length);
        assertNull(WholeGzip.decompress(two, 100_000), "two members");
    }

    @Test
    void neverReadsAnythingElseFromBrokenGzip() throws IOException {
        int read = 0;
        for (int i = 0; i < 20_000; i++) {
            byte[] broken = gzip(text(1 + random.nextInt(300)));
            broken[random.nextInt(broken.length)] = (byte) random.nextInt(256);
            byte[] content = WholeGzip.decompress(broken, 10_000);
            if (content != null) {
                read++;
                try (GzipReader reader = new GzipReader(new ByteArrayInputStream(broken))) {
                    assertArrayEquals(reader.readAllBytes(), content);
                }
            }
        }
        assertTrue(read > 0);
    }
}
