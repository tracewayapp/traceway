package com.tracewayapp.traceway.http;

import com.github.luben.zstd.Zstd;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CompressionTest {
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "''|NONE", "identity|NONE", "*|NONE", "gzip|GZIP", "zstd|ZSTD", "gzip, deflate, br, zstd|ZSTD",
            "gzip;q=1.0, zstd;q=0.5|GZIP", "gzip;q=0.5, ZSTD;Q=0.5|ZSTD", "zstd;q=0, gzip|GZIP", "gzip;q=0|NONE",
            "gzip;q=7, zstd|ZSTD", "gzip;q=x|NONE"})
    void choosesLikeGzhttp(String acceptEncoding, Compression want) {
        assertEquals(want, Compression.choose(acceptEncoding));
    }

    @Test
    void leavesCompressedTypesAndStreamsAlone() {
        assertTrue(Compression.worthwhile("application/json; charset=utf-8"));
        assertTrue(Compression.worthwhile(""));
        assertTrue(Compression.worthwhile("image/svg+xml"));
        assertFalse(Compression.worthwhile("image/jpeg"));
        assertFalse(Compression.worthwhile("application/zip"));
        assertFalse(Compression.worthwhile(" Text/Event-Stream"));
    }

    @Test
    void zstdRoundTrips() throws IOException {
        byte[] body = "traceway ".repeat(500).getBytes();
        byte[] packed = Compression.ZSTD.encode(body);
        assertTrue(packed.length < body.length);
        assertArrayEquals(body, Zstd.decompress(packed, body.length));
    }
}
