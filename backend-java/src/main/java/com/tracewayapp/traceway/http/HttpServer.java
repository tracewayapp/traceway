package com.tracewayapp.traceway.http;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.monitoring.Monitoring;
import org.eclipse.jetty.http.HttpCompliance;
import org.eclipse.jetty.http.HttpField;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.PreEncodedHttpField;
import org.eclipse.jetty.server.ConnectionMetaData;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.LocalConnector;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.server.handler.ErrorHandler;
import org.eclipse.jetty.util.BufferUtil;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.thread.QueuedThreadPool;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * The embedded Jetty server, configured to behave like the Go binary's {@code http.Server} wrapped in gzhttp:
 * 1 MB + 4 KB request heads (431 above, or past 500 header fields), {@code Vary: Accept-Encoding} and zstd or gzip on
 * dashboard responses of 1 KB or more, Date header, no Server header, lenient URIs, a 2-minute keep-alive idle
 * timeout, and unread bodies of up to 256 KB drained so the connection is reused.
 */
public final class HttpServer {
    public static final int MAX_HEADER_BYTES = (1 << 20) + 4096;
    public static final int MAX_HEADER_FIELDS = 500;
    static final long MAX_POST_HANDLER_READ_BYTES = 256 << 10;
    /** A longer answer goes out before its length is known to Go's server. */
    private static final int MAX_BYTES_BEFORE_CHUNKING = 2048;
    private static final List<String> UNCOMPRESSED_PREFIXES =
            List.of("/api/report", "/api/otel/", "/api/profiles/ingest", "/api/runners/", "/mcp");

    private final Router router;
    private final ClientIp clientIp;
    private final Server server;
    private final LocalConnector local;
    private final ExecutorService requests = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("http-", 0).factory());
    private final List<ServerConnector> connectors = new ArrayList<>();

    public HttpServer(Router router, ClientIp clientIp) {
        this.router = router;
        this.clientIp = clientIp;
        QueuedThreadPool pool = new QueuedThreadPool(64, 4);
        pool.setName("jetty");
        this.server = new Server(pool);
        server.setErrorHandler(new GoErrorHandler());
        server.setHandler(new Dispatcher());
        server.setStopTimeout(10_000);
        this.local = new LocalConnector(server, null, null, null, 1, new GoConnection.Factory(configuration()));
        server.addConnector(local);
    }

    private static HttpConfiguration configuration() {
        HttpConfiguration config = new HttpConfiguration();
        config.setRequestHeaderSize(MAX_HEADER_BYTES);
        // A header value reaches handlers as it was sent: "Content-Encoding: GZip" is not "gzip" to every Go handler.
        config.setHeaderCacheCaseSensitive(true);
        config.setSendServerVersion(false);
        config.setSendXPoweredBy(false);
        // Written after the handlers' headers, and left out of the answers to unreadable requests.
        config.setSendDateHeader(false);
        config.setHttpCompliance(HttpCompliance.RFC9110.with("GO", HttpCompliance.Violation.MULTILINE_FIELD_VALUE,
                HttpCompliance.Violation.MULTIPLE_CONTENT_LENGTHS, HttpCompliance.Violation.TRANSFER_ENCODING_WITH_CONTENT_LENGTH,
                HttpCompliance.Violation.UNSAFE_HOST_HEADER));
        config.setRelativeRedirectAllowed(true);
        config.setIdleTimeout(Duration.ofMinutes(2).toMillis());
        return config;
    }

    /**
     * Answers a request of this process, head and body as on the wire, without a socket.
     *
     * @return the whole answer, or null when it takes longer than the timeout
     */
    public byte[] exchange(byte[] request, Duration timeout) throws IOException {
        try {
            ByteBuffer answer = local.getResponse(ByteBuffer.wrap(request), false, timeout.toMillis(), TimeUnit.MILLISECONDS);
            return answer == null ? null : BufferUtil.toArray(answer);
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e.getMessage(), e);
        }
    }

    /**
     * Binds every port in order. A port that cannot be bound is logged and skipped; it is an error only when none
     * could be bound (Go's run.go).
     */
    public List<String> bind(List<String> ports) throws Exception {
        HttpConfiguration config = configuration();
        List<String> bound = new ArrayList<>();
        for (String port : ports) {
            ServerConnector connector = new ServerConnector(server, 1, 1, new GoConnection.Factory(config));
            try {
                int p = Integer.parseInt(port);
                connector.setPort(p);
                connector.setIdleTimeout(Duration.ofMinutes(2).toMillis());
                connector.setReuseAddress(true);
                connector.open();
            } catch (Exception e) {
                Log.logf("WARNING: not listening on :%s: %s", port, e.getMessage() == null ? e.toString() : e.getMessage());
                Monitoring.captureException(new IOException("could not listen on :" + port, e));
                continue;
            }
            server.addConnector(connector);
            connectors.add(connector);
            bound.add(":" + connector.getLocalPort());
        }
        if (bound.isEmpty()) {
            throw new IllegalStateException("could not listen on any port in PORTS=\"" + String.join(",", ports) + "\"");
        }
        return bound;
    }

    public void start() throws Exception {
        server.start();
        for (ServerConnector c : connectors) {
            Log.logf("Starting server on [::]:%d", c.getLocalPort());
        }
    }

    public int localPort() {
        return connectors.isEmpty() ? -1 : connectors.getFirst().getLocalPort();
    }

    public void stop() {
        try {
            server.stop();
        } catch (Exception e) {
            Log.error("stopping the HTTP server", e);
        }
        requests.shutdown();
    }

    // ---- dispatch ----------------------------------------------------------------------------------------------

    private final class Dispatcher extends org.eclipse.jetty.server.Handler.Abstract.NonBlocking {
        @Override
        public boolean handle(Request request, Response response, Callback callback) {
            requests.execute(() -> serve(request, response, callback));
            return true;
        }
    }

    private void serve(Request request, Response response, Callback callback) {
        try {
            if (request.getHeaders().size() > MAX_HEADER_FIELDS) {
                refuse(request, response, callback, 431);
                return;
            }
            String method = request.getMethod();
            GoConnection connection = GoConnection.of(request);
            RequestTarget target = RequestTarget.parse(method, connection.target());
            if (target == null) {
                refuse(request, response, callback, 400);
                return;
            }
            if (method.equals("OPTIONS") && connection.target().equals(RequestTarget.ASTERISK)) {
                connection.answer(new GoConnection.Verbatim(200, "HTTP/1.1 200 OK\r\nContent-Length: 0\r\nDate: "
                        + server.getDateField().getValue() + "\r\n\r\n", ""));
                response.write(true, null, callback);
                return;
            }
            Ctx c = new Ctx(this, request, response, target);
            run(c);
            finish(c, callback);
        } catch (Throwable t) {
            Log.error("serving request", t);
            callback.failed(t);
        }
    }

    private void run(Ctx c) {
        try {
            Router.Match m = router.match(c.method(), c.path());
            if (m.route() != null) {
                List<Handler> chain = new ArrayList<>(router.globalMiddleware());
                chain.addAll(m.route().handlers());
                c.start(chain, m.route().path(), m.params());
                c.writeHeaderNow();
                return;
            }
            if (m.trailingSlashRedirect()) {
                redirectTrailingSlash(c);
                return;
            }
            // gin's serveError: NoRoute with the status preset to 404, the default body only when nothing wrote.
            c.status(404);
            List<Handler> chain = new ArrayList<>(router.globalMiddleware());
            chain.addAll(router.noRouteHandlers());
            c.start(chain, "", Map.of());
            if (c.written()) {
                return;
            }
            if (c.responseStatus() == 404) {
                c.responseHeaders().set("Content-Type", "text/plain");
                c.write("404 page not found".getBytes(StandardCharsets.UTF_8));
                return;
            }
            c.writeHeaderNow();
        } catch (Throwable t) {
            recover(c, t);
        }
    }

    /** gin.Recovery: a panic becomes a 500 with no body unless a response was already written. */
    private void recover(Ctx c, Throwable t) {
        if (c.written()) {
            Log.localError(routeOf(c) + " failed after it had answered " + c.responseStatus(), t);
            return;
        }
        c.abortWithStatus(500);
        logError(c, t);
    }

    private void redirectTrailingSlash(Ctx c) {
        String p = c.path();
        String prefixHeader = c.header("X-Forwarded-Prefix");
        String prefix = GoUrl.cleanPath(prefixHeader);
        if (!prefix.equals(".")) {
            StringBuilder safe = new StringBuilder();
            for (int i = 0; i < prefix.length(); i++) {
                char ch = prefix.charAt(i);
                if ((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9') || ch == '/' || ch == '-') {
                    safe.append(ch);
                }
            }
            String cleaned = safe.toString().replaceAll("/{2,}", "/");
            p = cleaned + "/" + c.path();
        }
        String newPath = p + "/";
        if (p.length() > 1 && p.endsWith("/")) {
            newPath = p.substring(0, p.length() - 1);
        }
        c.redirect(c.method().equals("GET") ? 301 : 307, c.target().withPath(newPath));
    }

    void logError(Ctx c, Throwable err) {
        int status = c.responseStatus();
        Log.localError(status >= 500
                ? routeOf(c) + " answered " + status + " after " + c.elapsed().toMillis() + " ms"
                : "Error on " + routeOf(c), err);
    }

    /** The route's pattern: a path can hold a secret, such as an invitation or a password reset token. */
    private static String routeOf(Ctx c) {
        return c.method() + " " + (c.fullPath().isEmpty() ? "(no route)" : c.fullPath());
    }

    // ---- writing ----------------------------------------------------------------------------------------------

    private static boolean compressible(String path) {
        for (String prefix : UNCOMPRESSED_PREFIXES) {
            if (path.startsWith(prefix)) {
                return false;
            }
        }
        return true;
    }

    void commitStreaming(Ctx c) {
        Response response = c.jettyResponse();
        response.setStatus(c.responseStatus());
        HttpFields.Mutable headers = response.getHeaders();
        copyHeaders(c.responseHeaders(), headers);
        if (!headers.contains(HttpHeader.CONTENT_LENGTH) && !c.method().equals("HEAD") && Ctx.bodyAllowed(c.responseStatus())) {
            chunk(headers);
        }
    }

    /** Also for a connection that ends with the answer, where Jetty would let the end tell. It ignores this for HTTP/1.0. */
    private static void chunk(HttpFields.Mutable headers) {
        headers.put(HttpHeader.TRANSFER_ENCODING, "chunked");
    }

    private void finish(Ctx c, Callback callback) throws IOException {
        Response response = c.jettyResponse();
        if (c.streaming()) {
            OutputStream s = c.streamOrNull();
            try {
                s.close();
                callback.succeeded();
            } catch (IOException e) {
                callback.failed(e);
            }
            return;
        }
        int status = c.responseStatus();
        Headers h = c.responseHeaders();
        byte[] body = Ctx.bodyAllowed(status) ? c.bufferedBody() : new byte[0];
        boolean head = c.method().equals("HEAD");
        if (body.length > 0 && !h.has("Content-Type")) {
            h.set("Content-Type", Sniff.contentType(body));
        }
        if (compressible(c.path())) {
            h.add("Vary", "Accept-Encoding");
            Compression compression = Compression.choose(c.header("Accept-Encoding"));
            if (!head && body.length >= Compression.MIN_SIZE && compression != Compression.NONE && !h.has("Content-Encoding")
                    && !h.has("Content-Range") && Compression.worthwhile(h.get("Content-Type"))) {
                body = compression.encode(body);
                h.set("Content-Encoding", compression.token);
                h.del("Content-Length");
                h.del("Accept-Ranges");
            }
        }
        GoConnection connection = GoConnection.of(c.jettyRequest());
        if (connection.persistent() && !c.requestBody().drain(MAX_POST_HANDLER_READ_BYTES) || c.shouldClose()) {
            h.set("Connection", "close");
        }
        response.setStatus(status);
        HttpFields.Mutable headers = response.getHeaders();
        copyHeaders(h, headers);
        boolean declared = h.has("Content-Length");
        boolean large = !declared && body.length > MAX_BYTES_BEFORE_CHUNKING;
        if (declared) {
            connection.place(GoConnection.Length.SORTED);
        } else if (head && (large || body.length == 0)) {
            connection.place(GoConnection.Length.OMITTED);
        } else if (Ctx.bodyAllowed(status) && !large) {
            headers.put(HttpHeader.CONTENT_LENGTH, body.length);
        }
        if (large && !head) {
            chunk(headers);
        }
        if (head) {
            response.write(true, null, callback);
        } else if (large) {
            writeUnannounced(response, body, callback);
        } else {
            response.write(true, ByteBuffer.wrap(body), callback);
        }
    }

    /**
     * Go sorts the headers, adds the date, and writes values byte for byte, turning only line breaks into spaces; Jetty
     * would replace every control character, so a value that holds one is encoded beforehand.
     */
    private void copyHeaders(Headers from, HttpFields.Mutable to) {
        for (var e : new TreeMap<>(from.asMap()).entrySet()) {
            for (String v : e.getValue()) {
                String value = v.replace('\r', ' ').replace('\n', ' ');
                if (value.chars().anyMatch(ch -> ch < ' ' || ch == 0x7f)) {
                    to.add(new PreEncodedHttpField(e.getKey(), value));
                } else if (value.equals("keep-alive")) {
                    // Jetty leaves out a known header that says nothing new, so it must not recognize this one.
                    to.add(new HttpField(null, e.getKey(), value));
                } else {
                    to.add(e.getKey(), value);
                }
            }
        }
        if (!from.has("Date")) {
            to.add(server.getDateField());
        }
    }

    /** In two writes, since Jetty adds a Content-Length to an answer written at once. */
    private static void writeUnannounced(Response response, byte[] body, Callback callback) {
        response.write(false, ByteBuffer.wrap(body), Callback.from(() -> response.write(true, null, callback), callback::failed));
    }

    private static void refuse(Request request, Response response, Callback callback, int code) {
        refuse(request, response, callback, GoConnection.Verbatim.refusal(code, code + " " + StatusText.of(code)));
    }

    private static void refuse(Request request, Response response, Callback callback, GoConnection.Verbatim refusal) {
        GoConnection.of(request).answer(refusal);
        response.getHeaders().clear();
        response.setStatus(refusal.status());
        response.getHeaders().put(HttpHeader.CONNECTION, "close");
        writeUnannounced(response, refusal.body().getBytes(StandardCharsets.UTF_8), callback);
    }

    /** Answers a request Jetty could not parse in Go's words. */
    private static final class GoErrorHandler extends ErrorHandler {
        @Override
        public boolean handle(Request request, Response response, Callback callback) {
            GoConnection.Verbatim refusal = GoConnection.of(request).verbatim();
            if (refusal != null) {
                refuse(request, response, callback, refusal);
            } else {
                refuse(request, response, callback, Math.max(response.getStatus(), 400));
            }
            return true;
        }
    }

    // ---- client addresses ---------------------------------------------------------------------------------------

    String remoteIp(Request request) {
        ConnectionMetaData meta = request.getConnectionMetaData();
        SocketAddress addr = meta.getRemoteSocketAddress();
        if (addr instanceof InetSocketAddress isa && isa.getAddress() != null) {
            return IpAddresses.format(isa.getAddress());
        }
        return "";
    }

    static int remotePort(Request request) {
        return request.getConnectionMetaData().getRemoteSocketAddress() instanceof InetSocketAddress isa ? isa.getPort() : -1;
    }

    String clientIp(Ctx c) {
        return clientIp.resolve(c);
    }
}
