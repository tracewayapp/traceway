package com.tracewayapp.traceway.net;

import com.tracewayapp.traceway.http.Headers;
import com.tracewayapp.traceway.util.GoQuote;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeMap;

/** HTTP/1.1 on the wire as net/http writes requests and reads responses, malformed ones included. */
final class HttpWire {
    private HttpWire() {}

    private static final int MAX_CHUNK_LINE = 4096;
    private static final Set<String> WRITTEN_APART =
            Set.of("Host", "User-Agent", "Content-Length", "Transfer-Encoding", "Trailer");

    // ---- request ---------------------------------------------------------------------------------------------

    /** The bytes of a request. {@code extra} headers follow the request's own, as the transport adds them. */
    static byte[] request(String method, String target, String host, Headers headers, Headers extra, byte[] body) {
        StringBuilder b = new StringBuilder(method).append(' ').append(target).append(" HTTP/1.1\r\n");
        header(b, "Host", host);
        String agent = headers.has("User-Agent") ? clean(headers.get("User-Agent")) : "Go-http-client/1.1";
        if (!agent.isEmpty()) {
            header(b, "User-Agent", agent);
        }
        boolean sendsLength = method.equals("POST") || method.equals("PUT") || method.equals("PATCH");
        if (body.length > 0 || sendsLength) {
            header(b, "Content-Length", String.valueOf(body.length));
        }
        for (Headers part : List.of(headers, extra)) {
            new TreeMap<>(part.asMap()).forEach((name, values) -> {
                if (!WRITTEN_APART.contains(name)) {
                    values.forEach(v -> header(b, name, clean(v)));
                }
            });
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(b.append("\r\n").toString().getBytes(StandardCharsets.UTF_8));
        out.writeBytes(body);
        return out.toByteArray();
    }

    private static void header(StringBuilder b, String name, String value) {
        b.append(name).append(": ").append(value).append("\r\n");
    }

    private static String clean(String value) {
        return trim(value.replace('\n', ' ').replace('\r', ' '));
    }

    static String trim(String s) {
        int start = 0;
        int end = s.length();
        while (start < end && " \t\r\n".indexOf(s.charAt(start)) >= 0) {
            start++;
        }
        while (end > start && " \t\r\n".indexOf(s.charAt(end - 1)) >= 0) {
            end--;
        }
        return s.substring(start, end);
    }

    /** {@code validateHeaders}: null, or what is wrong with the first header that cannot be sent. */
    static String invalidHeader(Headers headers) {
        for (var e : headers.asMap().entrySet()) {
            if (!token(e.getKey())) {
                return "field name " + GoQuote.quote(e.getKey());
            }
            for (String v : e.getValue()) {
                if (v.chars().anyMatch(c -> c < ' ' && c != '\t' || c == 0x7f)) {
                    return "field value for " + GoQuote.quote(e.getKey());
                }
            }
        }
        return null;
    }

    static boolean token(String s) {
        return !s.isEmpty() && s.chars().allMatch(c -> c >= '0' && c <= '9' || c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z'
                || "!#$%&'*+-.^_`|~".indexOf(c) >= 0);
    }

    /** {@code httpguts.ValidHostHeader}. */
    static boolean validHost(String host) {
        return host.chars().allMatch(c -> c >= '0' && c <= '9' || c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z'
                || "!$%&'()*+,-.:;=[]_~".indexOf(c) >= 0);
    }

    // ---- response --------------------------------------------------------------------------------------------

    /** A response head; {@code status} is the text after the protocol version, {@code "403 Forbidden"}. */
    record Head(int code, String status, int major, int minor, Headers headers) {
        boolean atLeast11() {
            return major > 1 || major == 1 && minor >= 1;
        }
    }

    /** The connection's input, cut off with Go's error once response headers pass the transport's limit. */
    static final class Reader extends BufferedInputStream {
        private static final class Limited extends FilterInputStream {
            private long left;
            private final IOException exhausted;

            Limited(InputStream in, long limit, IOException exhausted) {
                super(in);
                this.left = limit;
                this.exhausted = exhausted;
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                if (left <= 0) {
                    if (exhausted != null) {
                        throw exhausted;
                    }
                    return -1;
                }
                int n = in.read(b, off, (int) Math.min(len, left));
                left -= Math.max(n, 0);
                return n;
            }
        }

        private final Limited limited;

        private Reader(Limited in) {
            super(in);
            this.limited = in;
        }

        /** {@code exhausted} null makes the limit read as the end of the stream. */
        static Reader of(InputStream in, long limit, IOException exhausted) {
            return new Reader(new Limited(in, limit, exhausted));
        }

        void unlimit() {
            limited.left = Long.MAX_VALUE;
        }

        /** A line without its end; null at the end of the stream. A last line without a newline still counts. */
        String line() throws IOException {
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            int b;
            while ((b = read()) >= 0 && b != '\n') {
                line.write(b);
            }
            if (b < 0 && line.size() == 0) {
                return null;
            }
            String text = line.toString(StandardCharsets.UTF_8);
            return b == '\n' && text.endsWith("\r") ? text.substring(0, text.length() - 1) : text;
        }

        boolean atEnd() throws IOException {
            return peek() < 0;
        }

        int peek() throws IOException {
            mark(1);
            int b = read();
            if (b >= 0) {
                reset();
            }
            return b;
        }
    }

    static Head readHead(Reader in) throws IOException {
        String line = in.line();
        if (line == null) {
            throw new EOFException();
        }
        int space = line.indexOf(' ');
        if (space < 0) {
            throw malformed("malformed HTTP response", line);
        }
        String proto = line.substring(0, space);
        String status = line.substring(space).replaceFirst("^ +", "");
        String code = status.split(" ", 2)[0];
        if (!code.matches("[0-9]{3}")) {
            if (code.matches("\\+[0-9]{2}")) {
                code = code.substring(1);
            } else {
                throw malformed("malformed HTTP status code", code);
            }
        }
        if (!proto.matches("HTTP/[0-9]\\.[0-9]")) {
            throw malformed("malformed HTTP version", proto);
        }
        return new Head(Integer.parseInt(code), status, proto.charAt(5) - '0', proto.charAt(7) - '0', readHeaders(in));
    }

    private static NetException malformed(String what, String value) {
        return new NetException(what + " " + GoQuote.quote(value));
    }

    private static Headers readHeaders(Reader in) throws IOException {
        Headers headers = new Headers();
        int first = in.peek();
        if (first == ' ' || first == '\t') {
            String line = trim(in.line());
            throw new NetException("malformed MIME header initial line: "
                    + GoQuote.quote(line.length() > 80 ? line.substring(0, 80) : line));
        }
        while (true) {
            String line = in.line();
            if (line == null) {
                throw new EOFException();
            }
            line = trim(line);
            if (line.isEmpty()) {
                return headers;
            }
            int colon = line.indexOf(':');
            if (colon < 0) {
                throw malformed("malformed MIME header: missing colon:", line);
            }
            StringBuilder folded = new StringBuilder(line);
            for (int next = in.peek(); next == ' ' || next == '\t'; next = in.peek()) {
                folded.append(' ').append(trim(in.line()));
            }
            String field = folded.toString();
            String name = field.substring(0, colon);
            String value = field.substring(colon + 1);
            boolean validName = !name.isEmpty() && name.chars().allMatch(c -> c == ' ' || token(String.valueOf((char) c)));
            if (!validName || value.chars().anyMatch(c -> c < ' ' && c != '\t' || c == 0x7f)) {
                throw malformed("malformed MIME header line:", field);
            }
            headers.add(name, value.replaceFirst("^[ \t]+", ""));
        }
    }

    // ---- body ------------------------------------------------------------------------------------------------

    /** The framing {@code readTransfer} settles on; {@code length} is -1 when the header names none. */
    record Body(InputStream stream, long length) {}

    static Body body(Reader in, Head head, String requestMethod) throws NetException {
        Headers h = head.headers();
        boolean chunked = false;
        if (h.has("Transfer-Encoding")) {
            List<String> raw = List.copyOf(h.values("Transfer-Encoding"));
            h.del("Transfer-Encoding");
            if (head.atLeast11()) {
                if (raw.size() != 1) {
                    throw new NetException("too many transfer encodings: "
                            + raw.stream().map(GoQuote::quote).toList().toString().replace(", ", " "));
                }
                if (!raw.getFirst().toLowerCase(Locale.ROOT).equals("chunked")) {
                    throw new NetException("unsupported transfer encoding: " + GoQuote.quote(raw.getFirst()));
                }
                chunked = true;
            }
        }
        long declared = contentLength(h);
        int code = head.code();
        if (requestMethod.equals("HEAD")) {
            return new Body(InputStream.nullInputStream(), declared);
        }
        if (code / 100 == 1 || code == 204 || code == 304) {
            return new Body(InputStream.nullInputStream(), 0);
        }
        if (chunked) {
            h.del("Content-Length");
            return new Body(new Chunked(in), -1);
        }
        if (declared < 0) {
            return new Body(in, -1);
        }
        return new Body(new Exactly(in, declared), declared);
    }

    private static long contentLength(Headers h) throws NetException {
        List<String> values = h.values("Content-Length");
        if (values.isEmpty()) {
            return -1;
        }
        String first = trim(values.getFirst());
        if (values.stream().anyMatch(v -> !trim(v).equals(first))) {
            throw new NetException("http: message cannot contain multiple Content-Length headers; got "
                    + values.stream().map(GoQuote::quote).toList().toString().replace(", ", " "));
        }
        h.set("Content-Length", first);
        if (first.isEmpty()) {
            throw new NetException("invalid empty Content-Length \"\"");
        }
        try {
            if (first.chars().allMatch(c -> c >= '0' && c <= '9')) {
                return Long.parseLong(first);
            }
        } catch (NumberFormatException e) {
            // Reported below.
        }
        throw new NetException("bad Content-Length " + GoQuote.quote(first));
    }

    /** A body of a declared length; the connection ending before it is an unexpected EOF. */
    private static final class Exactly extends InputStream {
        private final InputStream in;
        private long left;

        Exactly(InputStream in, long length) {
            this.in = in;
            this.left = length;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (left == 0) {
                return -1;
            }
            int n = in.read(b, off, (int) Math.min(len, left));
            if (n < 0) {
                throw new EOFException();
            }
            left -= n;
            return n;
        }
    }

    /** {@code internal.chunkedReader}, trailers included. */
    private static final class Chunked extends InputStream {
        private final Reader in;
        private long left;
        private boolean started;
        private boolean ended;
        private long excess;

        Chunked(Reader in) {
            this.in = in;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (ended) {
                return -1;
            }
            if (left == 0) {
                nextChunk();
                if (ended) {
                    return -1;
                }
            }
            int n = in.read(b, off, (int) Math.min(len, left));
            if (n < 0) {
                throw new EOFException();
            }
            left -= n;
            return n;
        }

        private void nextChunk() throws IOException {
            if (started) {
                byte[] end = in.readNBytes(2);
                if (end.length < 2) {
                    throw new EOFException();
                }
                if (end[0] != '\r' || end[1] != '\n') {
                    throw new NetException("malformed chunked encoding");
                }
            }
            started = true;
            String line = sizeLine();
            excess += line.length() + 2L;
            left = size(line.split(";", 2)[0].replaceFirst("[ \t]+$", ""));
            excess = Math.max(0, excess - 16 - 2 * left);
            if (excess > 16 * 1024) {
                throw new NetException("chunked encoding contains too much non-data");
            }
            if (left == 0) {
                ended = true;
                readTrailer();
            }
        }

        private String sizeLine() throws IOException {
            StringBuilder line = new StringBuilder();
            int b;
            while ((b = in.read()) != '\n') {
                if (b < 0) {
                    throw new EOFException();
                }
                line.append((char) b);
                if (line.length() > MAX_CHUNK_LINE) {
                    throw new NetException("header line too long");
                }
            }
            int cr = line.indexOf("\r");
            if (cr < 0) {
                throw new NetException("chunked line ends with bare LF");
            }
            if (cr != line.length() - 1) {
                throw new NetException("invalid CR in chunked line");
            }
            return line.substring(0, cr);
        }

        private static long size(String hex) throws NetException {
            if (hex.isEmpty()) {
                throw new NetException("empty hex number for chunk length");
            }
            long n = 0;
            for (int i = 0; i < hex.length(); i++) {
                int digit = Character.digit(hex.charAt(i), 16);
                if (digit < 0) {
                    throw new NetException("invalid byte in chunk length");
                }
                if (i == 16) {
                    throw new NetException("http chunk length too large");
                }
                n = n << 4 | digit;
            }
            return n < 0 ? Long.MAX_VALUE : n;
        }

        private void readTrailer() throws IOException {
            in.mark(MAX_CHUNK_LINE);
            byte[] ahead = in.readNBytes(2);
            if (ahead.length < 2) {
                throw new NetException("http: unexpected EOF reading trailer");
            }
            if (ahead[0] == '\r' && ahead[1] == '\n') {
                return;
            }
            in.reset();
            in.mark(MAX_CHUNK_LINE);
            String window = new String(in.readNBytes(MAX_CHUNK_LINE), StandardCharsets.ISO_8859_1);
            if (!window.contains("\r\n\r\n")) {
                throw new NetException("http: suspiciously long trailer after chunked body");
            }
            in.reset();
            readHeaders(in);
        }
    }
}
