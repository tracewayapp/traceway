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
        assertTrue(badChunk.contains("X-Attempt-0: unexpected EOF"), badChunk);
        assertTrue(badChunk.contains("X-Attempt-1: unexpected EOF"), badChunk);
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
