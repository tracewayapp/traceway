package com.tracewayapp.traceway.http;

import com.tracewayapp.traceway.http.binding.Binder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What Go's server puts on the wire, read from a plain socket. */
class HttpServerTest {
    private HttpServer server;

    @BeforeEach
    void start() throws Exception {
        Router router = new Router();
        router.root().post("/body", c -> {
            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    c.requestBody().buffer();
                } catch (IOException e) {
                    c.header("X-Attempt-" + attempt, e.getMessage());
                }
            }
            c.string(200, "read");
        });
        router.root().get("/path/:value", c -> {
            c.header("X-Last", "z");
            c.header("A-First", "a");
            c.string(200, c.param("value") + "?" + c.rawQuery());
        });
        router.root().post("/json", c -> {
            c.limitBody(20);
            try {
                c.string(200, c.bindJson(Named.class).name());
            } catch (Binder.BindException e) {
                c.string(400, e.getMessage());
            }
        });
        server = new HttpServer(router, new ClientIp(List.of(), ""));
        server.bind(List.of("0"));
        server.start();
    }

    record Named(String name) {}

    @AfterEach
    void stop() {
        server.stop();
    }

    private String exchange(String request) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", server.localPort())) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write(request.getBytes(StandardCharsets.ISO_8859_1));
            socket.shutdownOutput();
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        }
    }

    private static String get(String target) {
        return "GET " + target + " HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n";
    }

    @Test
    void aBrokenBodyStaysBroken() throws IOException {
        String badChunk = exchange("POST /body HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\nzz\r\n");
        assertTrue(badChunk.contains("X-Attempt-0: invalid byte in chunk length"), badChunk);
        assertTrue(badChunk.contains("X-Attempt-1: invalid byte in chunk length"), badChunk);
        String cutOff = exchange("POST /body HTTP/1.1\r\nHost: x\r\nContent-Length: 50\r\n\r\n{\"a\":");
        assertTrue(cutOff.contains("X-Attempt-0: unexpected EOF"), cutOff);
        assertTrue(cutOff.contains("X-Attempt-1: unexpected EOF"), cutOff);
    }

    private String json(String body) throws IOException {
        String answer = exchange("POST /json HTTP/1.1\r\nHost: x\r\nConnection: close\r\nContent-Length: " + body.length()
                + "\r\n\r\n" + body);
        return answer.substring(answer.indexOf("\r\n\r\n") + 4);
    }

    @Test
    void whatFollowsAJsonValueMayPassTheLimit() throws IOException {
        assertEquals("a", json("{\"name\":\"a\"} and much more than twenty bytes"));
        assertEquals("invalid character 'a' in literal null (expecting 'u')", json("name=a and much more than twenty bytes"));
        assertEquals("http: request body too large", json("{\"name\":\"longer than twenty bytes\"}"));
    }

    private static final String REFUSAL = "\r\nContent-Type: text/plain; charset=utf-8\r\nConnection: close\r\n\r\n";

    @Test
    void refusesInGoesWords() throws IOException {
        for (String line : List.of("400 Bad Request: missing required Host header", "400 Bad Request: malformed Host header",
                "400 Bad Request: invalid header name", "505 HTTP Version Not Supported: unsupported protocol version")) {
            String request = switch (line.substring(line.indexOf(": ") + 2)) {
                case "missing required Host header" -> "GET / HTTP/1.1\r\n\r\n";
                case "malformed Host header" -> "GET / HTTP/1.1\r\nHost: a b\r\n\r\n";
                case "invalid header name" -> "GET / HTTP/1.1\r\nHost: x\r\nBad Header: 1\r\n\r\n";
                default -> "GET / HTTP/2.0\r\nHost: x\r\n\r\n";
            };
            assertEquals("HTTP/1.1 " + line + REFUSAL + line, exchange(request));
        }
        assertEquals("HTTP/1.1 501 Not Implemented" + REFUSAL + "Unsupported transfer encoding",
                exchange("POST /body HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: gzip\r\n\r\n"));
        for (String line : List.of("GET /%zz HTTP/1.1", "GET  / HTTP/1.1", "GET /  HTTP/1.1", "GET / http/1.1", "\r\nGET / HTTP/1.1")) {
            assertEquals("HTTP/1.1 400 Bad Request" + REFUSAL + "400 Bad Request", exchange(line + "\r\nHost: x\r\n\r\n"), line);
        }
        assertTrue(exchange("GET / HTTP/3.0\r\nHost: x\r\n\r\n").startsWith("HTTP/1.1 505 "));
    }

    @Test
    void judgesTheWholeHead() {
        String line = "GET / HTTP/1.1\r\n";
        assertEquals(RequestHead.MISSING_HOST, RequestHead.refused(line + "Host : x\r\n\r\n"));
        assertEquals(RequestHead.MALFORMED_HOST, RequestHead.refused(line + "Bad Header: 1\r\nHost: a b\r\n\r\n"));
        assertEquals(RequestHead.BAD_REQUEST, RequestHead.refused(line + "Host: x\r\n: 1\r\n\r\n"));
        assertEquals(RequestHead.BAD_REQUEST, RequestHead.refused(line + "Host: x\r\nno colon\r\n\r\n"));
        assertEquals(RequestHead.BAD_REQUEST, RequestHead.refused(line + " short\r\n\r\n"));
        assertEquals(RequestHead.TOO_LARGE, RequestHead.refused(line + " " + "x".repeat(90) + "\r\n\r\n"));
    }

    @Test
    void takesTargetsLikeGo() throws IOException {
        assertTrue(exchange(get("http://y/path/a?b")).endsWith("\r\n\r\na?b"));
        assertTrue(exchange(get("/../path/a")).startsWith("HTTP/1.1 404 "));
        assertTrue(exchange(get("http://y/path/a/?")).contains("\r\nLocation: http://y/path/a?\r\n"));
        assertTrue(exchange("OPTIONS * HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
                .startsWith("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nDate: "));
    }

    @Test
    void anExpectationWithoutABodyKeepsTheConnection() throws IOException {
        String expecting = "GET /path/a HTTP/1.1\r\nHost: x\r\nExpect: 100-continue\r\n\r\n";
        String answers = exchange(expecting + expecting);
        assertEquals(3, answers.split("HTTP/1.1 200 OK", -1).length, answers);
        assertFalse(answers.contains("Connection: close"), answers);
    }

    @Test
    void framesLikeGo() throws IOException {
        assertTrue(exchange("GET /path/a HTTP/1.0\r\n\r\n").startsWith("HTTP/1.0 200 OK\r\n"));
        assertTrue(exchange(get("/path/" + "a".repeat(2047))).contains("\r\nContent-Length: 2048\r\n"));
        String large = exchange(get("/path/" + "a".repeat(2048)));
        assertTrue(large.contains("\r\nTransfer-Encoding: chunked\r\n"), large);
        assertFalse(large.contains("Content-Length"), large);
        assertTrue(large.contains("\r\nConnection: close\r\nTransfer-Encoding: chunked\r\n"), large);
        String cutShort = exchange("POST /body HTTP/1.1\r\nHost: x\r\nContent-Length: 50\r\n\r\n{");
        assertFalse(cutShort.contains("Connection: close"), cutShort);
    }

    @Test
    void headersAreSortedAndTheDateFollows() throws IOException {
        List<String> names = exchange(get("/path/a")).lines().skip(1).takeWhile(line -> !line.isEmpty())
                .map(line -> line.substring(0, line.indexOf(':'))).toList();
        assertEquals(List.of("A-First", "Content-Type", "Vary", "X-Last", "Date"), names.subList(0, 5));
    }

    @Test
    void aFragmentBelongsToTheTarget() throws IOException {
        assertTrue(exchange(get("/path/a#b")).endsWith("\r\n\r\na#b?"));
        assertTrue(exchange(get("/path/a?q#b")).endsWith("\r\n\r\na?q#b"));
    }

    @Test
    void unreadableRequestsGetGosShortAnswer() throws IOException {
        assertEquals("HTTP/1.1 400 Bad Request\r\nContent-Type: text/plain; charset=utf-8\r\nConnection: close\r\n\r\n400 Bad Request",
                exchange("G@T / HTTP/1.1\r\nHost: x\r\n\r\n"));
    }

    @Test
    void aFoldedHeaderIsAccepted() throws IOException {
        assertFalse(exchange("GET /path/a HTTP/1.1\r\nHost: x\r\nX: a\r\n folded\r\nConnection: close\r\n\r\n").contains("400"));
    }
}
