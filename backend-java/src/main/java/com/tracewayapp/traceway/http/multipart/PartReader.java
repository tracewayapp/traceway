package com.tracewayapp.traceway.http.multipart;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Takes a multipart body apart as Go's {@code mime/multipart} does, bodies with bare newlines included. */
final class PartReader {
    private static final int MAX_BOUNDARY_LINE = 4096;
    private static final String TRANSFER_ENCODING = "content-transfer-encoding";

    /**
     * One part, to be read to its end before the next one is asked for.
     *
     * @param headers by lowercase name
     */
    record Part(Map<String, List<String>> headers, InputStream body) {
        String header(String name) {
            List<String> values = headers.get(name);
            return values == null ? "" : values.getFirst();
        }
    }

    private final ByteScanner in;
    private final byte[] delimiter;
    private byte[] newline = {'\r', '\n'};
    private boolean started;

    PartReader(InputStream body, String boundary) {
        this.in = new ByteScanner(body);
        this.delimiter = ("--" + boundary).getBytes(StandardCharsets.UTF_8);
    }

    /** The next part, null after the last one. */
    Part next(long maxHeaderBytes, long maxHeaders) throws IOException {
        boolean blankSeen = false;
        while (true) {
            byte[] line = in.line(MAX_BOUNDARY_LINE);
            if (line == null) {
                throw new MultipartException("multipart: NextPart: line too long");
            }
            boolean complete = line.length > 0 && line[line.length - 1] == '\n';
            if (complete && isDelimiter(line)) {
                started = true;
                return part(maxHeaderBytes, maxHeaders);
            }
            if (isClosing(line)) {
                return null;
            }
            if (!complete) {
                throw new MultipartException("multipart: NextPart: EOF");
            }
            if (!started) {
                continue;
            }
            if (blankSeen || !rest(line, 0).equals(text(newline))) {
                throw new MultipartException("multipart: unexpected line in Next()");
            }
            blankSeen = true;
        }
    }

    private boolean isDelimiter(byte[] line) {
        if (!startsWithDelimiter(line)) {
            return false;
        }
        String after = afterSpace(rest(line, delimiter.length));
        if (!started && after.equals("\n")) {
            newline = new byte[] {'\n'};
        }
        return after.equals(text(newline));
    }

    private boolean isClosing(byte[] line) {
        if (!startsWithDelimiter(line) || !rest(line, delimiter.length).startsWith("--")) {
            return false;
        }
        String after = afterSpace(rest(line, delimiter.length + 2));
        return after.isEmpty() || after.equals(text(newline));
    }

    private boolean startsWithDelimiter(byte[] line) {
        return line.length >= delimiter.length
                && Arrays.equals(line, 0, delimiter.length, delimiter, 0, delimiter.length);
    }

    private static String rest(byte[] line, int from) {
        return new String(line, from, line.length - from, StandardCharsets.ISO_8859_1);
    }

    private static String text(byte[] bytes) {
        return new String(bytes, StandardCharsets.ISO_8859_1);
    }

    private static String afterSpace(String text) {
        int from = 0;
        while (from < text.length() && isBlank(text.charAt(from))) {
            from++;
        }
        return text.substring(from);
    }

    private static boolean isBlank(int c) {
        return c == ' ' || c == '\t';
    }

    private Part part(long maxHeaderBytes, long maxHeaders) throws IOException {
        Map<String, List<String>> headers = new Headers(maxHeaderBytes, maxHeaders).read();
        InputStream body = new Body();
        List<String> encoding = headers.get(TRANSFER_ENCODING);
        if (encoding != null && encoding.getFirst().equalsIgnoreCase("quoted-printable")) {
            headers.remove(TRANSFER_ENCODING);
            body = new QuotedPrintableStream(body);
        }
        return new Part(headers, body);
    }

    private final class Headers {
        private final Map<String, List<String>> headers = new LinkedHashMap<>();
        private long bytesLeft;
        private long headersLeft;

        Headers(long bytesLeft, long headersLeft) {
            this.bytesLeft = bytesLeft;
            this.headersLeft = headersLeft;
        }

        Map<String, List<String>> read() throws IOException {
            charge(0);
            if (in.ensure(1) > 0 && isBlank(in.peek(0))) {
                throw malformed();
            }
            for (String line = line(); !line.isEmpty(); line = line()) {
                add(line);
            }
            return headers;
        }

        private void add(String first) throws IOException {
            if (first.indexOf(':') < 0) {
                throw malformed();
            }
            StringBuilder joined = new StringBuilder(trim(first));
            while (in.ensure(1) > 0 && isBlank(in.peek(0))) {
                joined.append(' ').append(trim(line()));
                if (joined.length() > bytesLeft) {
                    throw new MultipartException.TooLarge();
                }
            }
            String line = joined.toString();
            String name = line.substring(0, line.indexOf(':'));
            String value = afterSpace(line.substring(name.length() + 1));
            if (name.isEmpty() || !name.chars().allMatch(c -> c == ' ' || MediaType.isTokenCharacter(c))
                    || value.chars().anyMatch(c -> (c < ' ' && c != '\t') || c == 0x7f)) {
                throw malformed();
            }
            if (--headersLeft < 0) {
                throw new MultipartException.TooLarge();
            }
            // Go keeps a name with spaces in it as it is, so it never is one of the names looked for.
            String key = name.indexOf(' ') < 0 ? name.toLowerCase(Locale.ROOT) : name;
            if (!headers.containsKey(key)) {
                charge(key.length() + MultipartForm.MAP_ENTRY_BYTES);
            }
            charge(value.length());
            headers.computeIfAbsent(key, k -> new ArrayList<>()).add(new String(value.getBytes(StandardCharsets.ISO_8859_1),
                    StandardCharsets.UTF_8));
        }

        private void charge(long bytes) throws MultipartException {
            bytesLeft -= bytes;
            if (bytesLeft < 0) {
                throw new MultipartException.TooLarge();
            }
        }

        /** Without its newline, one character per byte. */
        private String line() throws IOException {
            byte[] line = in.line(Math.toIntExact(bytesLeft + "\r\n".length()));
            if (line == null) {
                throw new MultipartException.TooLarge();
            }
            int length = line.length;
            if (length == 0 || line[length - 1] != '\n') {
                throw new MultipartException("unexpected EOF");
            }
            length--;
            if (length > 0 && line[length - 1] == '\r') {
                length--;
            }
            return new String(line, 0, length, StandardCharsets.ISO_8859_1);
        }

        private static String trim(String line) {
            int end = line.length();
            while (end > 0 && isBlank(line.charAt(end - 1))) {
                end--;
            }
            return afterSpace(line.substring(0, end));
        }

        private static MultipartException malformed() {
            return new MultipartException("malformed MIME header");
        }
    }

    /** What lies before the next delimiter. The newline in front of the delimiter belongs to it. */
    private final class Body extends InputStream {
        private final byte[] end = concat(newline, delimiter);
        private boolean any;
        private boolean ended;
        private int ready;

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] target, int offset, int length) throws IOException {
            if (ready == 0 && !ended) {
                ready = scan();
                any = true;
            }
            if (ready == 0) {
                return -1;
            }
            int count = Math.min(length, ready);
            ready -= count;
            return in.take(target, offset, count);
        }

        /** How many of the buffered bytes surely are data. */
        private int scan() throws IOException {
            int wanted = end.length + 2;
            int available = in.ensure(wanted);
            boolean last = available < wanted;
            if (!any && in.startsWith(0, delimiter) && isEnd(delimiter.length, available)) {
                ended = true;
                return 0;
            }
            for (int at = in.indexOf(end, 0); at >= 0; at = in.indexOf(end, at + 1)) {
                int after = at + end.length;
                if (!last && at > 0 && after + 2 > available) {
                    return at;
                }
                if (isEnd(after, available)) {
                    ended = true;
                    return at;
                }
            }
            if (!last) {
                return available - end.length + 1;
            }
            if (available == 0) {
                throw new MultipartException("unexpected EOF");
            }
            return available;
        }

        /** Whether what follows the boundary's text makes it one, and not just the start of a longer word. */
        private boolean isEnd(int after, int available) {
            if (after == available) {
                return true;
            }
            byte next = in.peek(after);
            return isBlank(next) || next == '\r' || next == '\n'
                    || (next == '-' && after + 1 < available && in.peek(after + 1) == '-');
        }

        private static byte[] concat(byte[] a, byte[] b) {
            byte[] joined = Arrays.copyOf(a, a.length + b.length);
            System.arraycopy(b, 0, joined, a.length, b.length);
            return joined;
        }
    }
}
