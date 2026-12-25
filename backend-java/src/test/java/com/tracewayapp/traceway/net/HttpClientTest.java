package com.tracewayapp.traceway.net;

import com.tracewayapp.traceway.net.Headers;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.zip.GZIPOutputStream;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Expected texts come from Go 1.27's net/http; the servers are local sockets answering with scripted bytes. */
class HttpClientTest {
    /** Answers each connection with what {@code answer} makes of the request head. */
    private static final class Server implements AutoCloseable {
        final ServerSocket socket;
        final List<String> requests = new CopyOnWriteArrayList<>();

        Server(ServerSocket socket, Function<String, byte[]> answer) {
            this.socket = socket;
            Thread.startVirtualThread(() -> {
                while (!socket.isClosed()) {
                    try (Socket c = socket.accept()) {
                        String head = readHead(c);
                        while (head != null) {
                            requests.add(head);
                            c.getOutputStream().write(answer.apply(head));
                            c.getOutputStream().flush();
                            head = head.startsWith("CONNECT") ? readHead(c) : null;
                        }
                    } catch (IOException e) {
                        // The client went away or the test is over.
                    }
                }
            });
        }

        static Server answering(Function<String, String> answer) throws IOException {
            return new Server(new ServerSocket(0), h -> answer.apply(h).getBytes(StandardCharsets.ISO_8859_1));
        }

        private static String readHead(Socket c) throws IOException {
            BufferedReader in = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.ISO_8859_1), 1);
            StringBuilder head = new StringBuilder();
            for (String line = in.readLine(); line != null && !line.isEmpty(); line = in.readLine()) {
                head.append(line).append('\n');
            }
            return head.isEmpty() ? null : head.toString();
        }

        String url() {
            return "http://127.0.0.1:" + socket.getLocalPort();
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    private static final HttpClient.Options DIRECT = new HttpClient.Options(true, false, Dialer.DIRECT, null, null);

    private static String fetch(HttpClient.Options options, HttpClient.Request request) {
        try (CallContext ctx = CallContext.withTimeout(Duration.ofSeconds(5));
             HttpClient.Response r = new HttpClient(options).send(ctx, request)) {
            return r.status() + " " + new String(r.body().readAllBytes(), StandardCharsets.UTF_8);
        } catch (HttpClient.RequestException e) {
            return e.reason();
        } catch (IOException e) {
            return "body: " + e.getMessage();
        }
    }

    private static HttpClient.Request get(String url) throws NetException {
        return HttpClient.Request.of("GET", url, null);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "HTTP/1.1 200 OK\\r\\nContent-Length: 2\\r\\n\\r\\nok|200 ok",
        "HTTP/1.1 200 OK\\r\\n\\r\\nuntil the end|200 until the end",
        "HTTP/1.1 100 Continue\\r\\n\\r\\nHTTP/1.1 204 No Content\\r\\n\\r\\n|`204 `",
        "HTTP/1.1 200 OK\\r\\nTransfer-Encoding: chunked\\r\\n\\r\\n3\\r\\nabc\\r\\n2;x=y\\r\\nde\\r\\n0\\r\\n\\r\\n|200 abcde",
        "HTTP/1.1 200 OK\\r\\nContent-Length: 10\\r\\n\\r\\nok|body: unexpected EOF",
        "HTTP/1.1 200 OK\\r\\nTransfer-Encoding: chunked\\r\\n\\r\\nzz\\r\\n|body: invalid byte in chunk length",
        "HTTP/1.1 200 OK\\r\\nTransfer-Encoding: chunked\\r\\n\\r\\n3\\r\\nabcde|body: malformed chunked encoding",
        "HTTP/1.1 200 OK\\r\\nTransfer-Encoding: gzip\\r\\n\\r\\n|net/http: HTTP/1.x transport connection broken: unsupported transfer encoding: \"gzip\"",
        "HTTP/1.1 200 OK\\r\\nContent-Length: x\\r\\n\\r\\n|net/http: HTTP/1.x transport connection broken: bad Content-Length \"x\"",
        "HTTP/1.1 200 OK\\r\\nno colon\\r\\n\\r\\n|net/http: HTTP/1.x transport connection broken: malformed MIME header: missing colon: \"no colon\"",
        "HTTP/1.1 200 OK\\r\\nA: b|net/http: HTTP/1.x transport connection broken: unexpected EOF",
        "SSH-2.0-OpenSSH\\r\\n|net/http: HTTP/1.x transport connection broken: malformed HTTP response \"SSH-2.0-OpenSSH\"",
        "HTTP/1.1 20 OK\\r\\n\\r\\n|net/http: HTTP/1.x transport connection broken: malformed HTTP status code \"20\"",
        "HTTP/x 200 OK\\r\\n\\r\\n|net/http: HTTP/1.x transport connection broken: malformed HTTP version \"HTTP/x\"",
        "|EOF"})
    void readsResponsesLikeGo(String answer, String want) throws Exception {
        String bytes = answer == null ? "" : answer.replace("\\r", "\r").replace("\\n", "\n");
        try (Server server = Server.answering(h -> bytes)) {
            assertEquals(want, fetch(DIRECT, get(server.url())));
        }
    }

    @Test
    void namesTheRequestInErrors() throws Exception {
        try (CallContext ctx = CallContext.withTimeout(Duration.ofSeconds(5))) {
            HttpClient client = new HttpClient(DIRECT);
            assertEquals("Post \"http://u:***@127.0.0.1:1/x\": dial tcp 127.0.0.1:1: connect: connection refused",
                    assertThrows(IOException.class, () -> client.send(ctx,
                            HttpClient.Request.of("POST", "http://u:p@127.0.0.1:1/x", new byte[0]))).getMessage());
            assertEquals("Get \"ftp://h/\": unsupported protocol scheme \"ftp\"",
                    assertThrows(IOException.class, () -> client.send(ctx, get("ftp://h/"))).getMessage());
            assertEquals("Get \"http://nothing.invalid/\": dial tcp: lookup nothing.invalid: no such host",
                    assertThrows(IOException.class, () -> client.send(ctx, get("http://nothing.invalid/"))).getMessage());
            HttpClient.Request bad = get("http://h/");
            bad.headers().set("x y", "1");
            assertEquals("Get \"http://h/\": net/http: invalid header field name \"x y\"",
                    assertThrows(IOException.class, () -> client.send(ctx, bad)).getMessage());
        }
        assertEquals("net/http: invalid method \"A B\"",
                assertThrows(NetException.class, () -> HttpClient.Request.of("A B", "http://h/", null)).getMessage());
    }

    @Test
    void endsWithTheDeadline() throws Exception {
        try (ServerSocket silent = new ServerSocket(0); CallContext ctx = CallContext.withTimeout(Duration.ofMillis(200))) {
            String url = "http://127.0.0.1:" + silent.getLocalPort() + "/";
            assertEquals("Get \"" + url + "\": context deadline exceeded",
                    assertThrows(IOException.class, () -> new HttpClient(DIRECT).send(ctx, get(url))).getMessage());
        }
    }

    @Test
    void writesHeadersInGoOrder() throws Exception {
        try (Server server = Server.answering(h -> "HTTP/1.1 204 No Content\r\n\r\n")) {
            HttpClient.Request r = HttpClient.Request.of("PUT", server.url() + "/a?b", "x".getBytes(StandardCharsets.UTF_8));
            r.headers().set("X-Z", "1");
            r.headers().set("Authorization", "a");
            fetch(DIRECT, r);
            assertEquals("PUT /a?b HTTP/1.1\nHost: 127.0.0.1:" + server.socket.getLocalPort()
                    + "\nUser-Agent: Go-http-client/1.1\nContent-Length: 1\nAuthorization: a\nX-Z: 1\n"
                    + "Accept-Encoding: gzip\nConnection: close\n", server.requests.getFirst());
        }
    }

    @Test
    void decompressesWhatItAskedFor() throws Exception {
        ByteArrayOutputStream packed = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(packed)) {
            gz.write("hello".getBytes(StandardCharsets.UTF_8));
        }
        String head = "HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\n\r\n";
        try (Server server = Server.answering(h -> head + packed.toString(StandardCharsets.ISO_8859_1));
             Server plain = Server.answering(h -> head + "this is not gzip")) {
            assertEquals("200 hello", fetch(DIRECT, get(server.url())));
            assertEquals("body: gzip: invalid header", fetch(DIRECT, get(plain.url())));
        }
    }

    @Test
    void followsRedirectsLikeGo() throws Exception {
        try (Server other = Server.answering(h -> "HTTP/1.1 200 OK\r\n\r\nother");
             Server server = Server.answering(h -> h.contains(" /start ")
                     ? "HTTP/1.1 302 Found\r\nLocation: /next\r\n\r\n"
                     : h.contains(" /next ")
                             ? "HTTP/1.1 307 Temporary Redirect\r\nLocation: http://localhost:" + other.socket.getLocalPort() + "/end\r\n\r\n"
                             : h.contains(" /none ") ? "HTTP/1.1 302 Found\r\n\r\nstay"
                                     : "HTTP/1.1 301 Moved\r\nLocation: /loop\r\n\r\n")) {
            HttpClient.Request r = HttpClient.Request.of("POST", server.url() + "/start", "x".getBytes(StandardCharsets.UTF_8));
            r.headers().set("Authorization", "secret");
            r.headers().set("Content-Type", "text/plain");
            r.headers().set("X-Kept", "1");
            assertEquals("200 other", fetch(DIRECT, r));
            String next = server.requests.get(1);
            assertTrue(next.startsWith("GET /next ") && next.contains("Authorization: secret") && !next.contains("Content-"), next);
            assertTrue(next.contains("Referer: " + server.url() + "/start\n"), next);
            String end = other.requests.getFirst();
            assertTrue(end.contains("X-Kept: 1") && !end.contains("Authorization"), end);
            assertEquals("302 stay", fetch(DIRECT, get(server.url() + "/none")));
            assertEquals("302 ", fetch(DIRECT.withRedirects(false), get(server.url() + "/start")));
            try (CallContext ctx = CallContext.withTimeout(Duration.ofSeconds(5))) {
                assertEquals("Get \"/loop\": stopped after 10 redirects", assertThrows(IOException.class,
                        () -> new HttpClient(DIRECT).send(ctx, get(server.url() + "/loop"))).getMessage());
            }
        }
    }

    @ParameterizedTest
    @CsvSource({
        "http://origin.example:80,http://ORIGIN.example/next,true", "https://origin.example,https://origin.example:443/next,true",
        "https://bücher.example,https://xn--bcher-kva.example/next,true", "https://σ.example,https://ς.example/next,false",
        "http://[2001:DB8::1],http://[2001:db8:0::1]:80/next,true", "http://[fe80::1%25eth0],http://[fe80::1%25ETH0]/next,false",
        "http://origin.example:8080,http://origin.example/next,false", "http://origin.example:443,https://origin.example/next,false",
        "http://origin.example,http://other.example/next,false"})
    void comparesOrigins(String from, String to, boolean same) throws Exception {
        assertEquals(same, HostOverride.sameOrigin(Url.parse(from), Url.parse(to)));
    }

    @Test
    void keepsTheUrlAsDestinationBehindAProxy() throws Exception {
        try (Server proxy = Server.answering(h -> h.startsWith("CONNECT") ? "HTTP/1.1 200 Connection Established\r\n\r\n"
                : "HTTP/1.1 204 No Content\r\n\r\n")) {
            ProxyEnv env = ProxyEnv.of(Map.of("HTTP_PROXY", proxy.url().replace("http://", "http://user:pass@")));
            HttpClient.Request r = get("http://origin.example:8080/health?ready=1");
            r.headers().set("Authorization", "Bearer monitor");
            r.headers().set("Proxy-Authorization", "override");
            HttpClient.Options options = new HttpClient.Options(true, false, Dialer.DIRECT, env, null);
            assertEquals("204 ", fetch(options.withHost(new HostOverride(r.url(), "status.example.com")), r));
            assertEquals("CONNECT origin.example:8080 HTTP/1.1\nHost: origin.example:8080\nUser-Agent: Go-http-client/1.1\n"
                    + "Proxy-Authorization: Basic dXNlcjpwYXNz\n", proxy.requests.get(0));
            String inner = proxy.requests.get(1);
            assertTrue(inner.startsWith("GET /health?ready=1 HTTP/1.1\nHost: status.example.com\n")
                    && !inner.contains("Proxy-Authorization"), inner);

            proxy.requests.clear();
            assertEquals("204 ", fetch(options, get("http://origin.example/x")));
            assertTrue(proxy.requests.getFirst().startsWith("GET http://origin.example/x HTTP/1.1\nHost: origin.example\n"));
        }
        try (Server refusing = Server.answering(h -> "HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n")) {
            ProxyEnv env = ProxyEnv.of(Map.of("http_proxy", refusing.url(), "https_proxy", refusing.url()));
            HttpClient.Options options = new HttpClient.Options(true, false, Dialer.DIRECT, env, null);
            HttpClient.Request r = get("http://origin.example/");
            assertEquals("proxy rejected CONNECT to origin.example:80 for the custom Host header (HTTP 403)",
                    fetch(options.withHost(new HostOverride(r.url(), "status.example.com")), r));
            assertEquals("Forbidden", fetch(options, get("https://origin.example/")));
        }
    }

    @ParameterizedTest
    @CsvSource({"http://skip.test/,false", "http://a.skip.test/,false", "http://noskip.test/,true", "http://sub.test/,true",
        "http://x.sub.test/,false", "http://star.test/,true", "http://y.star.test/,false", "http://port.test/,true",
        "http://port.test:81/,false", "http://upper.test/,false", "http://10.1.2.3/,false", "http://11.1.2.3/,true",
        "http://192.0.2.7:99/,false", "http://[2001:db8::1]:8080/,false", "http://[2001:db8::1]/,true",
        "http://localhost:1/,false", "http://127.9.9.9/,false", "http://[::1]/,false", "http://other.test:9/,true"})
    void matchesNoProxyLikeGo(String url, boolean proxied) throws Exception {
        ProxyEnv env = ProxyEnv.of(Map.of("HTTP_PROXY", "proxy:3128", "NO_PROXY",
                "skip.test, .sub.test,*.star.test,port.test:81,UPPER.TEST,10.0.0.0/8,192.0.2.7,[2001:db8::1]:8080,:9"));
        assertEquals(proxied, env.forUrl(Url.parse(url)) != null);
    }

    @Test
    void readsProxyVariables() throws Exception {
        Url target = Url.parse("http://site.test/");
        assertEquals("http://proxy:3128", ProxyEnv.of(Map.of("HTTP_PROXY", "proxy:3128")).forUrl(target).toString());
        assertEquals(null, ProxyEnv.of(Map.of("HTTP_PROXY", "proxy", "no_proxy", "x.test,*")).forUrl(target));
        assertThrows(NetException.class, () -> ProxyEnv.of(Map.of("HTTP_PROXY", "p", "REQUEST_METHOD", "GET")).forUrl(target));
    }

    /** A slow connection makes the client try the next address of a name, so more than one may come. */
    private static void answerInPlainText(ServerSocket server) {
        while (!server.isClosed()) {
            try {
                Socket c = server.accept();
                Thread.startVirtualThread(() -> {
                    try (c) {
                        c.getInputStream().read();
                        c.getOutputStream().write("HTTP/1.1 400 Bad Request\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                        c.getInputStream().readAllBytes();
                    } catch (IOException e) {
                        // The client closed the connection.
                    }
                });
            } catch (IOException e) {
                // The test is over.
            }
        }
    }

    /** What ClickHouse and PostgreSQL are asked with. */
    private static String overJavasClient(String url, List<X509Certificate> roots) throws Exception {
        try (var client = java.net.http.HttpClient.newBuilder().sslContext(Tls.trusting(roots)).build()) {
            return client.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString()).body();
        }
    }

    @Test
    void checksCertificatesLikeGo(@TempDir Path dir) throws Exception {
        Path store = dir.resolve("k.p12");
        Process keytool = new ProcessBuilder(System.getProperty("java.home") + "/bin/keytool", "-genkeypair", "-alias", "t",
                "-keyalg", "EC", "-dname", "CN=x", "-ext", "san=dns:localhost,dns:*.wild.test", "-storetype", "PKCS12", "-storepass", "secret",
                "-keystore", store.toString()).redirectErrorStream(true).start();
        keytool.getInputStream().readAllBytes();
        assertEquals(0, keytool.waitFor());
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (var in = Files.newInputStream(store)) {
            keys.load(in, "secret".toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(keys, "secret".toCharArray());
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(kmf.getKeyManagers(), null, null);
        try (Server server = new Server(context.getServerSocketFactory().createServerSocket(0),
                h -> "HTTP/1.1 200 OK\r\n\r\nsecure".getBytes(StandardCharsets.UTF_8));
             ServerSocket plain = new ServerSocket(0)) {
            Thread.startVirtualThread(() -> answerInPlainText(plain));
            String port = ":" + server.socket.getLocalPort();
            assertEquals("tls: failed to verify certificate: x509: certificate signed by unknown authority",
                    fetch(DIRECT, get("https://localhost" + port)));
            X509Certificate own = (X509Certificate) keys.getCertificate("t");
            assertEquals("secure", overJavasClient("https://localhost" + port, List.of(own)));
            assertThrows(SSLException.class, () -> overJavasClient("https://localhost" + port, List.of()));
            assertEquals("tls: failed to verify certificate: x509: cannot validate certificate for 127.0.0.1 because it doesn't contain any IP SANs",
                    fetch(DIRECT, get("https://127.0.0.1" + port)));
            assertEquals("200 secure", fetch(DIRECT.withoutTlsVerification(true), get("https://localhost" + port)));
            assertEquals("http: server gave HTTP response to HTTPS client",
                    fetch(DIRECT, get("https://localhost:" + plain.getLocalPort())));
        }
        var cert = (java.security.cert.X509Certificate) keys.getCertificate("t");
        CertificateVerifier.verifyHostname(cert, "a.wild.test");
        assertEquals("x509: certificate is valid for localhost, *.wild.test, not a.b.wild.test",
                assertThrows(CertificateVerifier.RefusedException.class,
                        () -> CertificateVerifier.verifyHostname(cert, "a.b.wild.test")).getMessage());
        assertTrue(assertThrows(CertificateVerifier.RefusedException.class, () -> new CertificateVerifier(List.of(cert),
                        cert.getNotAfter().toInstant().plusSeconds(1)).verify(new java.security.cert.X509Certificate[] {cert}, "localhost"))
                        .getMessage().startsWith("x509: certificate has expired or is not yet valid: current time "));
    }

    @Test
    void ignoresHeadersLikeGo() {
        Headers h = new Headers();
        h.set("a", "b\nc");
        assertEquals("field value for \"A\"", HttpWire.invalidHeader(h));
    }
}
