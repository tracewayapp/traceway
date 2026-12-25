package com.tracewayapp.traceway.web.multipart;

import com.tracewayapp.traceway.services.symbolication.upload.UploadedFile;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Expected values are what Go's {@code ParseMultipartForm} gives. */
class MultipartFormTest {
    private static final String TYPE = "multipart/form-data; boundary=test";
    private static final String END = "--test--\r\n";

    private static String part(String headers, String data) {
        return "--test\r\n" + headers + "\r\n\r\n" + data + "\r\n";
    }

    private static String file(String name, String data) {
        return part("Content-Disposition: form-data; name=\"files\"; filename=\"" + name + "\"", data);
    }

    private static String field(String name, String value) {
        return part("Content-Disposition: form-data; name=\"" + name + "\"", value);
    }

    /** Hands out one byte at a time, so every split of a boundary is seen. */
    private static MultipartForm parse(String type, String body) throws IOException {
        InputStream drip = new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)) {
            @Override
            public synchronized int read(byte[] target, int offset, int length) {
                return super.read(target, offset, Math.min(length, 1));
            }
        };
        return MultipartForm.parse(type, drip, 8 << 20);
    }

    private static List<String> files(String body) throws IOException {
        try (MultipartForm form = parse(TYPE, body)) {
            return form.files("files").stream().map(file -> {
                try {
                    return file.name() + "=" + new String(file.read(), StandardCharsets.UTF_8);
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            }).toList();
        }
    }

    @Test
    void readsFieldsAndFiles() throws Exception {
        String body = "preamble\r\n" + field("arch", "arm64") + field("arch", "x64") + file("dir/a.js", "x\r\n--tes\r\n--testing\r\n--test-")
                + file("empty", "") + END + "epilogue";
        assertEquals(List.of("a.js=x\r\n--tes\r\n--testing\r\n--test-", "empty="), files(body));
        try (MultipartForm form = parse(TYPE, body)) {
            assertEquals("arm64", form.value("arch"));
            assertEquals("", form.value("missing"));
        }
    }

    @Test
    void readsBodiesWithBareNewlines() throws Exception {
        assertEquals(List.of("a.js=x"), files(("pre\r\n" + file("a.js", "x") + END).replace("\r\n", "\n")));
    }

    @Test
    void aPartMayHaveNothingBeforeItsBoundary() throws Exception {
        assertEquals(List.of("a="),
                files("--test\r\nContent-Disposition: form-data; name=files; filename=a\r\n\r\n" + END));
    }

    @Test
    void joinsFoldedHeaders() throws Exception {
        assertEquals(List.of("a.js=x"),
                files(part("Content-Disposition: form-data;\r\n name=files;\r\n\tfilename=a.js", "x") + END));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"UTF-8''x%41 | xA", "UTF-8''x%4 | plain", "latin1''x%41 | plain", "UTF-8x%41 | plain",
            "UTF-8''%+fx | plain", "UTF-8''dir%2Fx | x"})
    void prefersTheExtendedFileName(String extended, String name) throws Exception {
        assertEquals(List.of(name + "=x"),
                files(part("Content-Disposition: form-data; name=files; filename=plain; filename*=" + extended, "x") + END));
    }

    @Test
    void keepsTheBackslashesOfWindowsPaths() throws Exception {
        assertEquals(List.of("C:\\dev\\a\".js=x"), files(file("C:\\dev\\a\\\".js", "x") + END));
    }

    /** Neither what they hold nor what they are called is of use. */
    @Test
    void skipsPartsWithoutAName() throws Exception {
        assertEquals(List.of("a=x"), files(part("X: y", "?") + part("Content-Disposition: form-data; name=files; name=other", "?")
                + part("Content-Disposition: attachment; name=files; filename=b", "?") + file("a", "x") + END));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "multipart/mixed; boundary=test", "multipart/form-data", "multipart/form-data; boundary=\"\"",
            "multipart/form-data; boundary", "text", "multipart/form-data; boundary=test; boundary=other",
            "multipart/form-data; boundary*=UTF-8''test", "multipart/form-data; boundary*0=te; boundary*1=st"})
    void refusesOtherTypes(String type) {
        assertThrows(MultipartException.class, () -> parse(type, file("a", "x") + END));
    }

    /** Only a second boundary is a contradiction; other parameters are nobody's business. */
    @ParameterizedTest
    @ValueSource(strings = {"multipart/form-data; boundary=test; boundary=test", "multipart/form-data; charset=a; charset=b; boundary=test",
            "multipart/form-data; boundary*=UTF-8''other; boundary=test", "Multipart/Form-Data ; BOUNDARY = \"test\" ;"})
    void readsTypesWithRepeatedParameters(String type) throws Exception {
        try (MultipartForm form = parse(type, file("a", "x") + END)) {
            assertEquals(1, form.files("files").size());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "--test\r\n", "--test\r\nno colon\r\n\r\nx\r\n--test--", "--test\r\n folded: first\r\n\r\nx\r\n--test--",
            "--test\r\nA B\u0001: x\r\n\r\nx\r\n--test--", "--test\r\nA: \u0001\r\n\r\nx\r\n--test--", "--test\r\nA: b\r\n\r\nx\r\n--tes"})
    void refusesBrokenBodies(String body) {
        assertThrows(MultipartException.class, () -> parse(TYPE, body));
    }

    @Test
    void limitsPartsAndHeaders() throws Exception {
        assertEquals(1000, files(file("a", "x").repeat(1000) + END).size());
        assertThrows(MultipartException.TooLarge.class, () -> files(file("a", "x").repeat(1001) + END));
        StringBuilder headers = new StringBuilder("X-0: v");
        for (int i = 1; i <= 10_000; i++) {
            headers.append("\r\nX-").append(i).append(": v");
        }
        assertThrows(MultipartException.TooLarge.class, () -> files(part(headers.toString(), "x") + END));
    }

    @Test
    void limitsTheBytesOfFields() {
        byte[] body = (field("a", "x".repeat(11 << 20)) + END).getBytes(StandardCharsets.UTF_8);
        assertThrows(MultipartException.TooLarge.class, () -> MultipartForm.parse(TYPE, new ByteArrayInputStream(body), 1 << 20));
    }

    @Test
    void readsFilesThatWentToDisk() throws Exception {
        byte[][] contents = {new byte[10], new byte[300_000], new byte[90], new byte[200_000]};
        Random random = new Random(1);
        java.io.ByteArrayOutputStream body = new java.io.ByteArrayOutputStream();
        for (int i = 0; i < contents.length; i++) {
            random.nextBytes(contents[i]);
            body.writeBytes(("--test\r\nContent-Disposition: form-data; name=files; filename=f" + i + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            body.writeBytes(contents[i]);
            body.writeBytes("\r\n".getBytes(StandardCharsets.UTF_8));
        }
        body.writeBytes(END.getBytes(StandardCharsets.UTF_8));
        try (MultipartForm form = MultipartForm.parse(TYPE, new ByteArrayInputStream(body.toByteArray()), 100)) {
            for (int i = 0; i < contents.length; i++) {
                UploadedFile file = form.files("files").get(i);
                assertEquals(contents[i].length, file.size());
                assertArrayEquals(contents[i], file.read());
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"a=3D=41b, a=Ab", "=+f, =+f", "=zz, =zz", "'ab=\r\ncd', abcd", "'a \t\r\nb', 'a\r\nb'", "'a= b\r\nc', 'a= b\r\nc'",
            "x=, x"})
    void decodesQuotedPrintable(String encoded, String decoded) throws Exception {
        assertEquals(List.of("a=" + decoded), files(quoted(encoded) + END));
    }

    @Test
    void refusesWhatIsNotQuotedPrintable() throws Exception {
        assertThrows(MultipartException.class, () -> files(quoted("a\u0001b") + END));
        assertThrows(MultipartException.class, () -> files(quoted("=") + END));
        assertEquals(1, files(quoted("y".repeat(4095) + "\n") + END).size());
        assertThrows(MultipartException.class, () -> files(quoted("y".repeat(4096) + "\n") + END));
    }

    private static String quoted(String data) {
        return part("Content-Disposition: form-data; name=files; filename=a\r\nContent-Transfer-Encoding: Quoted-Printable", data);
    }
}
