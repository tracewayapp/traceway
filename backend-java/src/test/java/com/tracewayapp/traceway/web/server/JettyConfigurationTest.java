package com.tracewayapp.traceway.web.server;

import com.github.luben.zstd.ZstdInputStream;
import com.tracewayapp.traceway.app.ServerOptions;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Storage;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;
import org.eclipse.jetty.server.NetworkConnector;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.util.thread.VirtualThreadPool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.jetty.servlet.JettyServletWebServerFactory;
import org.springframework.boot.web.server.WebServer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JettyConfigurationTest {
    private static final int REQUESTS = 400;

    /** A server with one servlet. */
    private record Running(WebServer server, int port) implements AutoCloseable {
        static Running with(HttpServlet servlet) {
            List<Server> servers = new ArrayList<>();
            JettyServletWebServerFactory factory = new JettyServletWebServerFactory();
            factory.setThreadPool(new VirtualThreadPool());
            Config config = new Config(Storage.SQLITE, name -> name.equals("PORTS") ? "0" : "");
            ServerOptions options = new ServerOptions(config, null, "", List.of());
            new JettyConfiguration().jetty(options, new InProcessHttp()).customize(factory);
            factory.addServerCustomizers(servers::add);
            WebServer server = factory.getWebServer(context -> context.addServlet("servlet", servlet).addMapping("/"));
            server.start();
            return new Running(server, ((NetworkConnector) servers.getFirst().getConnectors()[0]).getLocalPort());
        }

        @Override
        public void close() {
            server.stop();
        }
    }

    @Test
    void requestsThatWaitKeepNoOthersOut() throws Exception {
        CountDownLatch arrived = new CountDownLatch(REQUESTS);
        CountDownLatch answer = new CountDownLatch(1);
        List<Socket> clients = new ArrayList<>();
        try (Running server = Running.with(new HttpServlet() {
            @Override
            protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
                arrived.countDown();
                try {
                    answer.await();
                } catch (InterruptedException e) {
                    throw new IOException(e);
                }
            }
        })) {
            for (int i = 0; i < REQUESTS; i++) {
                Socket client = new Socket(InetAddress.getLoopbackAddress(), server.port());
                clients.add(client);
                client.getOutputStream().write("GET / HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            }
            assertTrue(arrived.await(20, TimeUnit.SECONDS), () -> arrived.getCount() + " requests wait for others to end");
        } finally {
            answer.countDown();
            for (Socket client : clients) {
                client.close();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"gzip, 2000", "gzip, 300000", "zstd, 2000", "zstd, 300000"})
    void anAnswerWrittenAtOnceIsCompressedInOnePiece(String encoding, int size) throws Exception {
        byte[] content = text(size);
        HttpResponse<byte[]> answer = answer(encoding, response -> {
            response.setBufferSize(size);
            response.setContentLength(size);
            response.getOutputStream().write(content);
        });
        assertEquals(encoding, answer.headers().firstValue("Content-Encoding").orElseThrow());
        assertEquals(answer.body().length, answer.headers().firstValueAsLong("Content-Length").orElseThrow());
        assertArrayEquals(content, decompressed(encoding, answer.body()));
        assertTrue(answer.body().length < size / 2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"gzip", "zstd"})
    void anAnswerInPartsArrivesWhole(String encoding) throws Exception {
        byte[] content = text(100_000);
        HttpResponse<byte[]> answer = answer(encoding, response -> {
            for (int from = 0; from < content.length; from += 9000) {
                response.getOutputStream().write(content, from, Math.min(9000, content.length - from));
                response.flushBuffer();
            }
        });
        assertEquals(encoding, answer.headers().firstValue("Content-Encoding").orElseThrow());
        assertArrayEquals(content, decompressed(encoding, answer.body()));
    }

    @Test
    void aShortAnswerIsNotCompressed() throws Exception {
        HttpResponse<byte[]> answer = answer("gzip", response -> response.getOutputStream().write(text(100)));
        assertEquals(Optional.empty(), answer.headers().firstValue("Content-Encoding"));
        assertArrayEquals(text(100), answer.body());
    }

    @FunctionalInterface
    private interface Answer {
        void write(HttpServletResponse response) throws IOException;
    }

    private static HttpResponse<byte[]> answer(String encoding, Answer answer) throws Exception {
        HttpServlet servlet = new HttpServlet() {
            @Override
            protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
                response.setContentType("application/json");
                answer.write(response);
            }
        };
        try (Running server = Running.with(servlet); HttpClient client = HttpClient.newHttpClient()) {
            HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + server.port() + "/"))
                    .header("Accept-Encoding", encoding).build();
            return client.send(request, HttpResponse.BodyHandlers.ofByteArray());
        }
    }

    private static byte[] text(int size) {
        StringBuilder text = new StringBuilder(size + 10);
        for (int i = 0; text.length() < size; i++) {
            text.append(i * 7919 % 1000).append(", ");
        }
        return text.substring(0, size).getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] decompressed(String encoding, byte[] body) throws IOException {
        InputStream compressed = new ByteArrayInputStream(body);
        try (InputStream in = encoding.equals("gzip") ? new GZIPInputStream(compressed) : new ZstdInputStream(compressed)) {
            return in.readAllBytes();
        }
    }
}
