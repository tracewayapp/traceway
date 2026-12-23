package com.tracewayapp.traceway.http;

import com.github.luben.zstd.Zstd;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.zip.GZIPOutputStream;

/** Response compression as gzhttp chooses it: zstd over gzip unless the client weighs gzip higher. */
enum Compression {
    NONE("") {
        @Override
        byte[] encode(byte[] body) {
            return body;
        }
    },
    GZIP("gzip") {
        @Override
        byte[] encode(byte[] body) throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream(body.length / 3 + 64);
            try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
                gz.write(body);
            }
            return out.toByteArray();
        }
    },
    ZSTD("zstd") {
        @Override
        byte[] encode(byte[] body) {
            return Zstd.compress(body, FASTEST_LEVEL);
        }
    };

    static final int MIN_SIZE = 1024;
    private static final int FASTEST_LEVEL = 1;
    private static final List<String> COMPRESSED_TYPES = List.of("compress", "zip", "snappy", "lzma", "xz", "zstd", "brotli", "stuffit");
    private static final List<String> COMPRESSED_PREFIXES = List.of("video/", "audio/", "image/jp");

    final String token;

    Compression(String token) {
        this.token = token;
    }

    abstract byte[] encode(byte[] body) throws IOException;

    static Compression choose(String acceptEncoding) {
        double gzip = weight(acceptEncoding, "gzip");
        double zstd = weight(acceptEncoding, "zstd");
        if (gzip <= 0 && zstd <= 0) {
            return NONE;
        }
        return zstd >= gzip ? ZSTD : GZIP;
    }

    /** The q-value of the first element naming the coding, 0 when none does; {@code *} is not honoured. */
    static double weight(String acceptEncoding, String coding) {
        for (String element : acceptEncoding.split(",")) {
            String[] parts = element.split(";");
            if (parts.length == 0 || !parts[0].strip().equalsIgnoreCase(coding)) {
                continue;
            }
            double q = 1;
            for (int i = 1; i < parts.length; i++) {
                String p = parts[i].strip();
                if (p.regionMatches(true, 0, "q=", 0, 2)) {
                    q = parse(p.substring(2));
                }
            }
            return q;
        }
        return 0;
    }

    private static double parse(String q) {
        try {
            double value = Double.parseDouble(q);
            return Double.isNaN(value) ? 0 : Math.clamp(value, 0, 1);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Content that is compressed already is left alone, and a stream must reach the client as it is written. */
    static boolean worthwhile(String contentType) {
        String type = contentType.strip().toLowerCase(Locale.ROOT);
        return !type.startsWith("text/event-stream")
                && COMPRESSED_TYPES.stream().noneMatch(type::contains)
                && COMPRESSED_PREFIXES.stream().noneMatch(type::startsWith);
    }
}
