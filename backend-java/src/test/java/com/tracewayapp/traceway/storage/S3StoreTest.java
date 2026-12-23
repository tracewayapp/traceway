package com.tracewayapp.traceway.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class S3StoreTest {
    private static final byte[] CONTENT = {1, 2, 3};

    private final CountDownLatch released = new CountDownLatch(1);
    private final AtomicInteger requests = new AtomicInteger();
    private HttpServer server;
    private S3Store store;

    /** The object "hangs" is not answered until the test is over, "broken" fails every time. */
    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/bucket/", exchange -> {
            try (exchange) {
                requests.incrementAndGet();
                String key = exchange.getRequestURI().getPath().substring("/bucket/".length());
                if (key.equals("hangs")) {
                    released.await();
                }
                exchange.sendResponseHeaders(key.equals("broken") ? 503 : 200, CONTENT.length);
                exchange.getResponseBody().write(CONTENT);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        store = new S3Store("bucket", "eu-central-1", "http://127.0.0.1:" + server.getAddress().getPort(),
                AwsCredentials.configured("key", "secret"));
    }

    @AfterEach
    void stop() {
        released.countDown();
        server.stop(0);
    }

    @Test
    void allCallsShareTheLimit() throws Exception {
        ObjectStore limited = store.within(Duration.ofMillis(400));
        assertArrayEquals(CONTENT, limited.read("there"));
        IOException late = assertTimeoutPreemptively(Duration.ofSeconds(10),
                () -> assertThrows(IOException.class, () -> limited.read("hangs")));
        assertTrue(late.getMessage().contains("context deadline exceeded"), late.getMessage());
        int before = requests.get();
        assertThrows(IOException.class, () -> limited.read("broken"));
        assertTrue(requests.get() - before <= 1, "no attempt may follow the end of the limit");
        assertArrayEquals(CONTENT, store.read("there"));
    }

    @Test
    void triesAFailingServerThreeTimes() {
        assertThrows(IOException.class, () -> store.read("broken"));
        assertEquals(3, requests.get());
    }
}
