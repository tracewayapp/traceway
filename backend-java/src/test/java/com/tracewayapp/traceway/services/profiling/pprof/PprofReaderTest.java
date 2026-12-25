package com.tracewayapp.traceway.services.profiling.pprof;

import com.tracewayapp.traceway.services.sdkconfig.opamp.ProtoWriter;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** What {@code google/pprof} answers for broken and legacy files. */
class PprofReaderTest {
    private static final String PARSE = "parsing profile: ";
    private static final String MALFORMED = "malformed profile: ";

    private static ProtoWriter message() {
        return new ProtoWriter();
    }

    private static byte[] join(byte[]... parts) {
        ByteArrayOutputStream joined = new ByteArrayOutputStream();
        Arrays.stream(parts).forEach(joined::writeBytes);
        return joined.toByteArray();
    }

    private static byte[] type() {
        return message().message(1, message().number(1, 1).number(2, 2)).toByteArray();
    }

    private static byte[] sample(int location, long... values) {
        return message().message(2, message().numbers(1, location).numbers(2, values)).toByteArray();
    }

    private static byte[] location(int id, int function) {
        return message().message(4, message().number(1, id).message(4, message().number(1, function))).toByteArray();
    }

    private static byte[] function(int id, int name) {
        return message().message(5, message().number(1, id).number(2, name)).toByteArray();
    }

    private static byte[] strings() {
        ProtoWriter strings = message();
        List.of("", "cpu", "ns", "main").forEach(text -> strings.repeatedText(6, text));
        return strings.toByteArray();
    }

    private static byte[] good() {
        return join(type(), sample(1, 5), location(1, 1), function(1, 3), strings());
    }

    private static byte[] gzip(byte[] content) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
            gzip.write(content);
        }
        return out.toByteArray();
    }

    private static byte[] words(long... words) {
        ByteBuffer buffer = ByteBuffer.allocate(words.length * Long.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        Arrays.stream(words).forEach(buffer::putLong);
        return buffer.array();
    }

    static List<Arguments> refused() throws Exception {
        byte[] zipped = gzip(good());
        byte[] badChecksum = zipped.clone();
        badChecksum[zipped.length - 8] ^= 1;
        byte[] mapping = message().message(3, message().number(1, 4)).toByteArray();
        return List.of(
                Arguments.of(good(), null),
                Arguments.of(zipped, null),
                Arguments.of(join(good(), message().number(99, 5).toByteArray()), null),
                Arguments.of(new byte[0], PARSE + "empty input file"),
                Arguments.of(join(good(), message().number(9, 5).number(9, 6).toByteArray()), PARSE + "concatenated profiles detected"),
                Arguments.of(join(sample(1, 5), location(1, 1), function(1, 3), strings()), MALFORMED + "missing sample type information"),
                Arguments.of(join(type(), sample(1, 5, 6), location(1, 1), function(1, 3), strings()),
                        MALFORMED + "mismatch: sample has 2 values vs. 1 types"),
                Arguments.of(join(type(), sample(9, 5), location(1, 1), function(1, 3), strings()), MALFORMED + "sample has nil location"),
                Arguments.of(join(good(), mapping, mapping), MALFORMED + "multiple mappings with same id: 4"),
                Arguments.of(join(good(), function(1, 3)), MALFORMED + "multiple functions with same id: 1"),
                Arguments.of(join(type(), sample(1, 5), location(1, 0), function(1, 3), strings()),
                        MALFORMED + "location id: 1 has a line with nil function"),
                Arguments.of(join(type(), sample(1, 5), location(1, 1), function(1, 99), strings()), PARSE + "unrecognized profile format"),
                Arguments.of(badChecksum, "decompressing profile: gzip: invalid checksum"),
                Arguments.of(words(0, 3, 0, 10, 0, 1, 1000), PARSE + "unrecognized profile format"));
    }

    @ParameterizedTest
    @MethodSource
    void refused(byte[] file, String error) {
        check(file, error);
    }

    static List<Arguments> legacy() {
        String heap = "heap profile: 1: 2 [3: 4] @ heap/1048576\n";
        return List.of(
                Arguments.of("bad", PARSE + "unrecognized profile format"),
                Arguments.of("goroutine profile: total 3\n1 @ 0x1 0x2\n", null),
                Arguments.of("goroutine profile: total 3\n09 @ 0x1\n", PARSE + "malformed profile format"),
                Arguments.of("--- Thread 1 (name: main/1) stack: ---\n  0x1\n--- Memory map: ---\n", null),
                Arguments.of(heap + "0: 2 [3: 4] @ 0x1\n", PARSE + "inuse count was 0 but inuse bytes was 2"),
                Arguments.of(heap + "zzz\n", PARSE + "unexpected number of sample values: got 0, want 6"),
                Arguments.of(heap + "1: 2 [3: 4] @ 0x11111111111111111111\n", PARSE + "malformed sample: 1: 2 [3: 4] @ "
                        + "0x11111111111111111111: failed to parse as hex 64-bit number: 0x11111111111111111111"),
                Arguments.of("--- contention:\n99999999999999999999 1 @ 0x1\n", PARSE + "malformed sample: 99999999999999999999 1 @ 0x1: "
                        + "strconv.ParseInt: parsing \"99999999999999999999\": value out of range"),
                Arguments.of("--- heapz 1 ---\nformat = java\nresolution = bytes\n10 0 @ 0xa\n",
                        PARSE + "parsing sample 10 0 @ 0xa: second value must be non-zero"),
                Arguments.of("--- contentionz 1 ---\nformat = java\n1 2 @ 0xa\n", PARSE + "missing sample type information"),
                Arguments.of("x".repeat(70_000), PARSE + "bufio.Scanner: token too long"));
    }

    @ParameterizedTest
    @MethodSource
    void legacy(String file, String error) {
        check(file.getBytes(StandardCharsets.UTF_8), error);
    }

    private static void check(byte[] file, String error) {
        if (error == null) {
            assertDoesNotThrow(() -> PprofReader.read(file));
        } else {
            assertEquals(error, assertThrows(PprofException.class, () -> PprofReader.read(file)).getMessage());
        }
    }

    /** A sampled heap is scaled up to what the program allocated. */
    @Test
    void namesTheFunctionsOfAJavaProfile() throws Exception {
        PprofProfile heap = PprofReader.read(("--- heapz 1 ---\nformat = java\nresolution = bytes\n10 20 @ 0xa 0xb\n"
                + "0xa com.Foo.bar (Foo.java:3)\n0xb com.Main.main (Main.java:9)\n").getBytes(StandardCharsets.UTF_8));
        PprofProfile.Sample sample = heap.samples().getFirst();
        assertEquals(List.of(List.of("com.Foo.bar"), List.of("com.Main.main")),
                sample.stack().stream().map(PprofProfile.Location::functions).toList());
        assertEquals(10_485_765, sample.values()[heap.sampleTypes().indexOf(new PprofProfile.SampleType("inuse_space", "bytes"))]);
    }
}
