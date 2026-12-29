package com.tracewayapp.traceway.db.clickhouse;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** What the client makes of answers however they arrive, and when it keeps a connection. */
@Timeout(20)
class ServerConnectionsTest {
    private static final byte[] HEAD = "POST / HTTP/1.1\r\nHost: here\r\nContent-Length: ".getBytes(StandardCharsets.US_ASCII);
    /** An answer the server closes the connection after. */
    private static final String THEN_CLOSE = "\0close";

    private ServerSocket server;
    private ServerConnections connections;
    /** Each is written part by part, so the client sees it in pieces. */
    private final BlockingQueue<List<String>> answers = new LinkedBlockingQueue<>();
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final AtomicInteger accepted = new AtomicInteger();
    private boolean isRepeatable;

    @BeforeEach
    void start() throws IOException {
        server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread.ofVirtual().start(() -> {
            while (!server.isClosed()) {
                try {
                    Socket client = server.accept();
                    accepted.incrementAndGet();
                    Thread.ofVirtual().start(() -> serve(client));
                } catch (IOException e) {
                    return;
                }
            }
        });
        connections = new ServerConnections(URI.create("http://127.0.0.1:" + server.getLocalPort()), null, Duration.ofSeconds(2));
    }

    @AfterEach
    void stop() throws IOException {
        server.close();
    }

    private void serve(Socket client) {
        try (client) {
            client.setTcpNoDelay(true);
            InputStream in = client.getInputStream();
            while (true) {
                ByteArrayOutputStream head = new ByteArrayOutputStream();
                while (!head.toString(StandardCharsets.US_ASCII).endsWith("\r\n\r\n")) {
                    int next = in.read();
                    if (next < 0) {
                        return;
                    }
                    head.write(next);
                }
                String text = head.toString(StandardCharsets.US_ASCII);
                int size = Integer.parseInt(text.substring(text.indexOf("Content-Length: ") + 16).trim());
                requests.add(new String(in.readNBytes(size), StandardCharsets.ISO_8859_1));
                for (String part : answers.take()) {
                    if (part.equals(THEN_CLOSE)) {
                        return;
                    }
                    client.getOutputStream().write(part.getBytes(StandardCharsets.ISO_8859_1));
                    Thread.sleep(5);
                }
            }
        } catch (IOException e) {
            // The client gave the connection up.
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private ServerAnswer ask(String body, Duration limit) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.ISO_8859_1);
        return connections.request(HEAD, bytes, bytes.length, System.nanoTime() + limit.toNanos(), isRepeatable);
    }

    private ServerAnswer ask(String body) throws IOException {
        return ask(body, Duration.ofSeconds(10));
    }

    private String answer(String... parts) throws IOException {
        answers.add(List.of(parts));
        try (ServerAnswer answer = ask("q")) {
            return answer.status() + " " + new String(answer.readAllBytes(), StandardCharsets.ISO_8859_1);
        }
    }

    @Test
    void readsABodyHoweverItIsDelimitedAndKeepsTheConnection() throws IOException {
        assertEquals("200 hello", answer("HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nhello"));
        assertEquals("200 hello you",
                answer("HTTP/1.1 200 OK\r\ntransfer-encoding: chunked\r\n\r\n5\r\nhello\r\n4;x=y\r\n you\r\n0\r\n\r\n"));
        assertEquals("200 hello you", answer("HTTP/1.1 20", "0 OK\r\nTransfer-Enc", "oding: chunked\r", "\n\r\n5\r", "\nhel",
                "lo\r", "\n4\r\n", " you\r\n0\r\nTrailer: x", "\r\n\r", "\n"));
        assertEquals("404 ", answer("HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n"));
        assertEquals("204 ", answer("HTTP/1.1 204 No Content\r\n\r\n"));
        assertEquals(1, accepted.get());
        assertEquals("200 to the end", answer("HTTP/1.1 200 OK\r\n\r\nto the", " end", THEN_CLOSE));
        assertEquals("200 x", answer("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: 1\r\n\r\nx"));
        assertEquals("200 x", answer("HTTP/1.0 200 OK\r\nContent-Length: 1\r\n\r\nx"));
        assertEquals("200 x", answer("HTTP/1.1 200 OK\r\nKeep-Alive: timeout=0\r\nContent-Length: 1\r\n\r\nx"));
        assertEquals(4, accepted.get());
    }

    @Test
    void readsWhatClickHouseSaysOfAFailure() throws IOException {
        answers.add(List.of("HTTP/1.1 500 Internal Server Error\r\nx-clickhouse-exception-code: 241\r\nContent-Encoding: zstd\r\n"
                + "Content-Length: 0\r\n\r\n"));
        ServerAnswer answer = ask("q");
        assertEquals("500 241 zstd", answer.status() + " " + answer.exceptionCode() + " " + answer.encoding());
    }

    @Test
    void anAnswerNobodyReadsToTheEndLeavesTheConnectionUsable() throws IOException {
        answers.add(List.of("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n", "0\r\n\r\n"));
        try (ServerAnswer answer = ask("q")) {
            assertEquals('h', answer.read());
        }
        assertEquals("200 x", answer("HTTP/1.1 200 OK\r\nContent-Length: 1\r\n\r\nx"));
        assertEquals(1, accepted.get());
    }

    @Test
    void requestsAtTheSameTimeHaveAConnectionEach() throws IOException {
        answers.add(List.of("HTTP/1.1 200 OK\r\nContent-Length: 1\r\n\r\n"));
        answers.add(List.of("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n"));
        ServerAnswer first = ask("1");
        ask("2");
        assertEquals(2, accepted.get());
        assertEquals(200, first.status());
    }

    /** A request that nobody can send again must not find out by itself. */
    @ParameterizedTest
    @CsvSource({"false, 20", "true, 100"})
    void aConnectionTheServerClosedIsNotUsedAgain(boolean isRepeatable, long millis) throws Exception {
        this.isRepeatable = isRepeatable;
        answer("HTTP/1.1 200 OK\r\nContent-Length: 1\r\n\r\nx", THEN_CLOSE);
        Thread.sleep(millis);
        assertEquals("200 y", answer("HTTP/1.1 200 OK\r\nContent-Length: 1\r\n\r\ny"));
        assertEquals(2, accepted.get());
    }

    @Test
    void anAnswerThatEndsEarlyIsAFailure() {
        assertThrows(EOFException.class, () -> answer("HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nhel", THEN_CLOSE));
        assertThrows(EOFException.class, () -> answer("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n",
                THEN_CLOSE));
        assertThrows(EOFException.class, () -> answer("HTTP/1.1 200", THEN_CLOSE));
        assertThrows(IOException.class, () -> answer("SSH-2.0-OpenSSH\r\n"));
        assertThrows(IOException.class, () -> answer("HTTP/1.1 200 OK\r\nX: " + "x".repeat(20_000) + "\r\n\r\n"));
    }

    @Test
    void anAnswerHasToBeThereInTime() {
        long start = System.nanoTime();
        assertThrows(SocketTimeoutException.class, () -> ask("q", Duration.ofMillis(100)));
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5));
    }

    /** With more than the system takes for a server that never reads. */
    @Test
    void aRequestHasToBeWrittenInTime() throws IOException {
        try (ServerSocket deaf = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            ServerConnections toDeaf = new ServerConnections(URI.create("http://127.0.0.1:" + deaf.getLocalPort()), null,
                    Duration.ofSeconds(2));
            byte[] body = new byte[20_000_000];
            assertThrows(SocketTimeoutException.class,
                    () -> toDeaf.request(HEAD, body, body.length, System.nanoTime() + Duration.ofMillis(200).toNanos(), true));
        }
    }

    @Test
    void interruptingTheThreadClosesItsConnection() throws Exception {
        CompletableFuture<Throwable> failure = new CompletableFuture<>();
        Thread asking = Thread.ofVirtual().start(() -> {
            try {
                ask("q");
                failure.complete(null);
            } catch (IOException e) {
                failure.complete(Thread.currentThread().isInterrupted() ? e : new AssertionError("not interrupted", e));
            }
        });
        while (requests.isEmpty()) {
            Thread.sleep(5);
        }
        asking.interrupt();
        assertTrue(failure.get(5, TimeUnit.SECONDS) instanceof IOException);
    }

    @Test
    void aLargeBodyArrivesWhole() throws IOException {
        String body = "0123456789".repeat(300_000);
        answers.add(List.of("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n"));
        ask(body).close();
        assertArrayEquals(body.getBytes(StandardCharsets.ISO_8859_1), requests.getFirst().getBytes(StandardCharsets.ISO_8859_1));
    }

    @Test
    void nothingListening() throws IOException {
        ServerSocket closed = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        closed.close();
        for (String address : List.of("127.0.0.1:" + closed.getLocalPort(), "no_such.invalid:1")) {
            ServerConnections nowhere = new ServerConnections(URI.create("http://" + address), null, Duration.ofSeconds(2));
            assertThrows(ConnectException.class,
                    () -> nowhere.request(HEAD, HEAD, 0, System.nanoTime() + Duration.ofSeconds(10).toNanos(), true));
        }
    }
}
