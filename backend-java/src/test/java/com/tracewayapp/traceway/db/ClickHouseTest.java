package com.tracewayapp.traceway.db;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import com.tracewayapp.traceway.db.ClickHouse.ClickHouseException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** What the client makes of answers a real server gives only under load. */
class ClickHouseTest {
    private HttpServer server;
    private ClickHouse clickHouse;
    private volatile int status;
    private volatile String answer;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] body = answer.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        clickHouse = new ClickHouse("http://127.0.0.1:" + server.getAddress().getPort(), "default", "", "default", AsyncInserts.OFF);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private ClickHouseException refused(int status, String answer) {
        this.status = status;
        this.answer = answer;
        return assertThrows(ClickHouseException.class, () -> clickHouse.exec("INSERT INTO t VALUES (1)"));
    }

    @Test
    void anExceptionAfterTheStatusIsNoSuccess() {
        ClickHouseException e = refused(200, "Code: 241. DB::Exception: Memory limit exceeded. (MEMORY_LIMIT_EXCEEDED)");
        assertEquals(241, e.code());
        assertTrue(e.transient_());
        assertEquals("code: 241, message: Memory limit exceeded", e.getMessage());
        assertEquals(62, refused(200, "\nCode: 62. DB::Exception: Syntax error. (SYNTAX_ERROR)").code());
    }

    @Test
    void anEmptyAnswerIsSuccess() {
        status = 200;
        answer = "";
        assertDoesNotThrow(() -> clickHouse.exec("INSERT INTO t VALUES (1)"));
    }

    @Test
    void aProxyThatIsOverloadedIsWorthARetry() {
        assertTrue(refused(503, "upstream").transient_());
    }
}
