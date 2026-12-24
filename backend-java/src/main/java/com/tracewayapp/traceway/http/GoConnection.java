package com.tracewayapp.traceway.http;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import org.eclipse.jetty.http.HttpCompliance;
import org.eclipse.jetty.http.HttpException;
import org.eclipse.jetty.http.HttpField;
import org.eclipse.jetty.http.HttpGenerator;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpParser;
import org.eclipse.jetty.http.HttpVersion;
import org.eclipse.jetty.http.MetaData;
import org.eclipse.jetty.io.Connection;
import org.eclipse.jetty.io.EndPoint;
import org.eclipse.jetty.server.Connector;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.internal.HttpConnection;
import org.eclipse.jetty.util.BufferUtil;

/**
 * Jetty's HTTP/1 connection where Go's {@code net/http} is different on the wire: it takes request targets Jetty has no
 * URI for, refuses other requests, words its refusals itself and says when a body broke off how it did.
 *
 * <p>Jetty builds its parser, generator and request handler in the superclass's constructor, so no field here has an
 * initializer: it would undo what they stored.
 */
final class GoConnection extends HttpConnection {
    private static final String BARE_LF = HttpCompliance.Violation.LF_CHUNK_TERMINATION.getDescription();
    private static final Set<String> BAD_TRAILERS = Set.of("content-length", "trailer", "transfer-encoding");
    private static final String REFUSAL_HEADERS = "\r\nContent-Type: text/plain; charset=utf-8\r\nConnection: close\r\n\r\n";
    private static final String CLOSED_AND_CHUNKED = "\r\nConnection: close\r\nTransfer-Encoding: chunked";
    private static final String LENGTH_LINE = "\r\nContent-Length: ";

    /** An answer whose head is written as it stands here. */
    record Verbatim(int status, String head, String body) {
        static Verbatim refusal(int status, String line, String body) {
            return new Verbatim(status, "HTTP/1.1 " + line + REFUSAL_HEADERS, body);
        }

        static Verbatim refusal(int status, String line) {
            return refusal(status, line, line);
        }
    }

    /** Where an answer's Content-Length goes: the server's own comes last, a handler's among the handler's headers. */
    enum Length { LAST, SORTED, OMITTED }

    private Handler handler;
    private String target;
    private String host;
    private boolean chunked;
    private int encodings;
    private boolean badTrailer;
    private String bodyError;
    private HttpField expectation;
    private boolean hasBody;
    /** Old clients send a line break after the body of a POST, which Go skips and Jetty does too. */
    private boolean afterPost;
    /** The buffer that starts with the head of the request being read; null when the head came in pieces. */
    private ByteBuffer head;
    private Verbatim verbatim;
    private Length length;

    private GoConnection(HttpConfiguration config, Connector connector, EndPoint endPoint) {
        super(config, connector, endPoint);
    }

    static final class Factory extends HttpConnectionFactory {
        Factory(HttpConfiguration config) {
            super(config);
        }

        @Override
        public Connection newConnection(Connector connector, EndPoint endPoint) {
            return configure(new GoConnection(getHttpConfiguration(), connector, endPoint), connector, endPoint);
        }
    }

    static GoConnection of(Request request) {
        return (GoConnection) request.getConnectionMetaData();
    }

    /** The request's target as sent. */
    String target() {
        return target;
    }

    /** The Host header, {@code ""} without one. */
    String host() {
        return host == null ? "" : host;
    }

    /** What Go's body reader says about a body that cannot be read to its end. */
    String bodyError() {
        return bodyError == null ? "unexpected EOF" : bodyError;
    }

    /** Whether the client lets the connection be used again. */
    boolean persistent() {
        return getGenerator().isPersistent();
    }

    /** The answer the server gives by itself to the current request, or null. */
    Verbatim verbatim() {
        return verbatim;
    }

    void answer(Verbatim answer) {
        verbatim = answer;
    }

    void place(Length place) {
        length = place;
    }

    @Override
    protected HttpStreamOverHTTP1 newHttpStream(String method, String uri, HttpVersion version) {
        target = uri;
        afterPost = method.equals("POST");
        return super.newHttpStream(method, "/", version);
    }

    @Override
    protected RequestHandler newRequestHandler() {
        handler = new Handler();
        return handler;
    }

    @Override
    protected HttpParser newHttpParser(HttpCompliance compliance) {
        HttpParser parser = new Parser(handler, getHttpConfiguration().getRequestHeaderSize(), compliance);
        parser.setHeaderCacheSize(getHttpConfiguration().getHeaderCacheSize());
        parser.setHeaderCacheCaseSensitive(getHttpConfiguration().isHeaderCacheCaseSensitive());
        return parser;
    }

    @Override
    protected HttpGenerator newHttpGenerator() {
        return new Generator();
    }

    private Verbatim refusal(HttpException failure) {
        String reason = failure.getReason() == null ? "" : failure.getReason();
        if (encodings > 0 && !chunked || reason.startsWith("Bad Transfer-Encoding")) {
            return Verbatim.refusal(501, "501 Not Implemented", "Unsupported transfer encoding");
        }
        return switch (failure.getCode()) {
            case 414, 431 -> RequestHead.TOO_LARGE;
            case 417 -> new Verbatim(417, "HTTP/1.1 417 Expectation Failed\r\nConnection: close\r\nDate: "
                    + getServer().getDateField().getValue() + "\r\nContent-Length: 0\r\n\r\n", "");
            case 426, 505 -> RequestHead.UNSUPPORTED_VERSION;
            default -> head != null ? RequestHead.refused(StandardCharsets.ISO_8859_1.decode(head).toString())
                    : reason.equals("No Host") ? RequestHead.MISSING_HOST : RequestHead.BAD_REQUEST;
        };
    }

    private final class Handler extends RequestHandler {
        @Override
        public void messageBegin() {
            target = null;
            host = null;
            chunked = false;
            encodings = 0;
            badTrailer = false;
            bodyError = null;
            expectation = null;
            hasBody = false;
            verbatim = null;
            length = Length.LAST;
            super.messageBegin();
        }

        @Override
        public void parsedHeader(HttpField field) {
            String value = field.getValue() == null ? "" : field.getValue();
            if (field.getHeader() == HttpHeader.TRANSFER_ENCODING) {
                encodings++;
                chunked = encodings == 1 && value.equalsIgnoreCase("chunked");
            } else if (field.getHeader() == HttpHeader.TRAILER) {
                badTrailer |= field.getValueList().stream().map(name -> name.toLowerCase(Locale.ROOT)).anyMatch(BAD_TRAILERS::contains);
            } else if (field.getHeader() == HttpHeader.HOST) {
                host = value;
                if (value.isBlank()) {
                    return;
                }
            } else if (field.getHeader() == HttpHeader.CONTENT_LENGTH) {
                hasBody |= !value.equals("0");
            } else if (field.getHeader() == HttpHeader.EXPECT && value.equalsIgnoreCase("100-continue")) {
                expectation = field;
                return;
            }
            super.parsedHeader(field);
        }

        @Override
        public boolean headerComplete() {
            if (encodings > 0 && !chunked) {
                throw new HttpException.RuntimeException(501);
            }
            if (chunked && badTrailer) {
                throw new HttpException.RuntimeException(400);
            }
            if (host != null && !RequestHead.isHost(host)) {
                throw new HttpException.RuntimeException(400);
            }
            // Without a body nobody waits for the 100, but Jetty would close the connection of whoever did not get it.
            if (expectation != null && (hasBody || chunked)) {
                super.parsedHeader(expectation);
            }
            return super.headerComplete();
        }

        @Override
        public void badMessage(HttpException failure) {
            verbatim = refusal(failure);
            super.badMessage(failure);
        }

        /** Go lets the end of the connection speak for itself when a body of a declared length is cut short. */
        @Override
        public void earlyEOF() {
            super.earlyEOF();
            if (!chunked) {
                getGenerator().setPersistent(true);
            }
        }
    }

    private final class Parser extends HttpParser {
        Parser(RequestHandler handler, int maxHeaderBytes, HttpCompliance compliance) {
            super(handler, maxHeaderBytes, compliance);
        }

        @Override
        public boolean parseNext(ByteBuffer buffer) {
            if (!isState(State.START)) {
                return super.parseNext(buffer);
            }
            Verbatim refusal = refusedLine(buffer);
            if (refusal != null) {
                BufferUtil.clear(buffer);
                handler.messageBegin();
                badMessage(new HttpException.RuntimeException(refusal.status()));
                return false;
            }
            head = buffer.duplicate();
            try {
                return super.parseNext(buffer);
            } finally {
                head = null;
            }
        }

        /** Null for a line that Go takes, and for one that arrives in pieces, which is left to Jetty. */
        private Verbatim refusedLine(ByteBuffer buffer) {
            int start = buffer.position();
            if (afterPost && start < buffer.limit() && buffer.get(start) < ' ') {
                return null;
            }
            int end = start;
            while (end < buffer.limit() && buffer.get(end) != '\n') {
                end++;
            }
            return end == buffer.limit() ? null
                    : RequestHead.refusedLine(StandardCharsets.ISO_8859_1.decode(buffer.slice(start, end - start)).toString());
        }

        @Override
        protected void badMessage(HttpException failure) {
            bodyError = switch (getState()) {
                case CHUNKED_CONTENT, CHUNK_SIZE -> BARE_LF.equals(failure.getReason())
                        ? "chunked line ends with bare LF" : "invalid byte in chunk length";
                case CHUNK_END -> "malformed chunked encoding";
                default -> null;
            };
            super.badMessage(failure);
        }
    }

    private final class Generator extends HttpGenerator {
        @Override
        public Result generateResponse(MetaData.Response info, boolean head, ByteBuffer header, ByteBuffer chunk,
                ByteBuffer content, boolean last) throws IOException {
            boolean starts = isState(State.START) && info != null && header != null;
            Result result = super.generateResponse(info, head, header, chunk, content, last);
            if (starts && result == Result.FLUSH && info.getStatus() >= 200) {
                amend(header, info.getHttpVersion());
            }
            return result;
        }

        private void amend(ByteBuffer header, HttpVersion version) {
            if (verbatim != null) {
                write(header, verbatim.head);
                return;
            }
            if (length != Length.LAST || !isPersistent()) {
                String head = StandardCharsets.ISO_8859_1.decode(header.duplicate()).toString();
                write(header, placed(head).replace("\r\nTransfer-Encoding: chunked\r\nConnection: close", CLOSED_AND_CHUNKED));
            }
            if (version == HttpVersion.HTTP_1_0) {
                header.put(header.position() + "HTTP/1.".length(), (byte) '0');
            }
        }

        private static void write(ByteBuffer header, String text) {
            BufferUtil.clearToFill(header);
            header.put(text.getBytes(StandardCharsets.ISO_8859_1));
            BufferUtil.flipToFlush(header, 0);
        }
    }

    private String placed(String head) {
        int at = head.indexOf(LENGTH_LINE);
        if (at < 0 || length == Length.LAST) {
            return head;
        }
        int end = head.indexOf("\r\n", at + 2);
        String line = head.substring(at, end);
        String rest = head.substring(0, at) + head.substring(end);
        if (length == Length.OMITTED) {
            return rest;
        }
        int before = rest.indexOf("\r\n");
        while (rest.startsWith("\r\n", before) && rest.substring(before).compareTo(line) < 0
                && !rest.startsWith("\r\n\r\n", before)) {
            before = rest.indexOf("\r\n", before + 2);
        }
        return rest.substring(0, before) + line + rest.substring(before);
    }
}
