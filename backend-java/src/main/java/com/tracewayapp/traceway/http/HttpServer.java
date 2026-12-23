package com.tracewayapp.traceway.http;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.monitoring.Monitoring;
import org.eclipse.jetty.http.HttpCompliance;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.UriCompliance;
import org.eclipse.jetty.server.ConnectionMetaData;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.server.handler.ErrorHandler;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.thread.QueuedThreadPool;

import java.io.ByteArrayOutputStream;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.GZIPOutputStream;

/**
 * The embedded Jetty server, configured to behave like the Go binary's {@code http.Server} wrapped in gzhttp:
 * 1 MB + 4 KB request heads (431 above, or past 500 header fields), {@code Vary: Accept-Encoding} and gzip on
 * dashboard responses of 1 KB or more, Date header, no Server header, lenient URIs, a 2-minute keep-alive idle
 * timeout, and unread bodies of up to 256 KB drained so the connection is reused.
 */
public final class HttpServer {
    public static final int MAX_HEADER_BYTES = (1 << 20) + 4096;
    public static final int MAX_HEADER_FIELDS = 500;
    static final long MAX_POST_HANDLER_READ_BYTES = 256 << 10;
    private static final List<String> UNCOMPRESSED_PREFIXES =
            List.of("/api/report", "/api/otel/", "/api/profiles/ingest", "/api/runners/", "/mcp");

    private final Router router;
    private final ClientIp clientIp;
    private final Server server;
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
    }

    /**
     * Binds every port in order. A port that cannot be bound is logged and skipped; it is an error only when none
     * could be bound (Go's run.go).
     */
    public List<String> bind(List<String> ports) throws Exception {
        HttpConfiguration config = new HttpConfiguration();
        config.setRequestHeaderSize(MAX_HEADER_BYTES);
        // A header value reaches handlers as it was sent: "Content-Encoding: GZip" is not "gzip" to every Go handler.
        config.setHeaderCacheCaseSensitive(true);
        config.setSendServerVersion(false);
        config.setSendXPoweredBy(false);
        config.setSendDateHeader(true);
        config.setUriCompliance(UriCompliance.UNSAFE);
        config.setHttpCompliance(HttpCompliance.RFC9110);
        config.setRelativeRedirectAllowed(true);
        config.setIdleTimeout(Duration.ofMinutes(2).toMillis());
        List<String> bound = new ArrayList<>();
        for (String port : ports) {
            ServerConnector connector = new ServerConnector(server, 1, 1, new HttpConnectionFactory(config));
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
                plainError(response, callback, 431);
                return;
            }
            String rawPath = request.getHttpURI().getPath();
            if (rawPath == null || rawPath.isEmpty()) {
                rawPath = "/";
            }
            String path;
            try {
                path = GoUrl.pathUnescape(rawPath);
            } catch (GoUrl.EscapeException e) {
                plainError(response, callback, 400);
                return;
            }
            String query = request.getHttpURI().getQuery();
            Ctx c = new Ctx(this, request, response, request.getMethod(), path, rawPath, query == null ? "" : query);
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
        Log.localError("[Recovery] panic recovered: " + c.method() + " " + c.path(), t);
        if (!c.written()) {
            c.abortWithStatus(500);
        }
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
        String url = GoUrl.escapePath(newPath);
        if (!c.rawQuery().isEmpty()) {
            url += "?" + c.rawQuery();
        }
        c.redirect(c.method().equals("GET") ? 301 : 307, url);
    }

    void logError(Ctx c, Throwable err) {
        Log.localError("Error on " + c.method() + " " + c.path(), err);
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
        for (var e : c.responseHeaders().asMap().entrySet()) {
            for (String v : e.getValue()) {
                headers.add(e.getKey(), v);
            }
        }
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
            if (!head && body.length >= 1024 && !h.has("Content-Encoding") && acceptsGzip(c.header("Accept-Encoding"))
                    && compressibleType(h.get("Content-Type"))) {
                body = gzip(body);
                h.set("Content-Encoding", "gzip");
                h.del("Content-Length");
                h.del("Accept-Ranges");
            }
        }
        if (!c.requestBody().drain(MAX_POST_HANDLER_READ_BYTES) || c.shouldClose()) {
            h.set("Connection", "close");
        }
        response.setStatus(status);
        HttpFields.Mutable headers = response.getHeaders();
        for (var e : h.asMap().entrySet()) {
            for (String v : e.getValue()) {
                headers.add(e.getKey(), v);
            }
        }
        if (Ctx.bodyAllowed(status) && !h.has("Content-Length") && !h.has("Transfer-Encoding")) {
            headers.put(HttpHeader.CONTENT_LENGTH, body.length);
        }
        response.write(true, head ? ByteBuffer.allocate(0) : ByteBuffer.wrap(body), callback);
    }

    private static boolean compressibleType(String contentType) {
        String ct = contentType.trim().toLowerCase();
        if (ct.startsWith("text/event-stream")) {
            return false;
        }
        if (ct.isEmpty()) {
            return true;
        }
        for (String s : List.of("compress", "zip", "snappy", "lzma", "xz", "zstd", "brotli", "stuffit")) {
            if (ct.contains(s)) {
                return false;
            }
        }
        for (String s : List.of("video/", "audio/", "image/jp")) {
            if (ct.startsWith(s)) {
                return false;
            }
        }
        return true;
    }

    /** gzhttp's parseEncodingGzip: the q-value of gzip in Accept-Encoding is above zero. */
    static boolean acceptsGzip(String header) {
        for (String part : header.split(",")) {
            String[] pieces = part.split(";");
            if (!pieces[0].trim().equalsIgnoreCase("gzip")) {
                continue;
            }
            double q = 1;
            for (int i = 1; i < pieces.length; i++) {
                String p = pieces[i].trim();
                if (p.startsWith("q=")) {
                    try {
                        q = Double.parseDouble(p.substring(2));
                    } catch (NumberFormatException e) {
                        q = 0;
                    }
                }
            }
            return q > 0;
        }
        return false;
    }

    private static byte[] gzip(byte[] body) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(body.length / 3 + 64);
        try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
            gz.write(body);
        }
        return out.toByteArray();
    }

    private static void plainError(Response response, Callback callback, int code) {
        String text = code + " " + StatusText.of(code);
        response.setStatus(code);
        response.getHeaders().put(HttpHeader.CONTENT_TYPE, "text/plain; charset=utf-8");
        response.getHeaders().put(HttpHeader.CONNECTION, "close");
        response.write(true, ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8)), callback);
    }

    /** Jetty's answer to a request it could not parse, worded like Go's ({@code 431 Request Header Fields Too Large}). */
    private static final class GoErrorHandler extends ErrorHandler {
        @Override
        public boolean handle(Request request, Response response, Callback callback) {
            int code = response.getStatus();
            Object attr = request.getAttribute(ErrorHandler.ERROR_STATUS);
            if (attr instanceof Integer i) {
                code = i;
            }
            if (code == 414) {
                code = 431;
            }
            if (code < 400) {
                code = 400;
            }
            if (code >= 500 && request.getAttribute(ErrorHandler.ERROR_EXCEPTION) == null) {
                code = 400;
            }
            response.getHeaders().clear();
            plainError(response, callback, code);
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
