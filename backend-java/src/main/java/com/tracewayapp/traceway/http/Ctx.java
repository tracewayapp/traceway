package com.tracewayapp.traceway.http;

import com.tracewayapp.traceway.http.binding.Binder;
import com.tracewayapp.traceway.json.GoJson;
import org.eclipse.jetty.http.HttpField;
import org.eclipse.jetty.io.Content;
import org.eclipse.jetty.io.SocketChannelEndPoint;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;

import java.io.ByteArrayOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HexFormat;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * One request, the Java {@code *gin.Context}. Handlers run on a virtual thread and block freely.
 *
 * <p>The response is buffered: status, headers and body are collected and written once the chain has finished
 * (that is what lets {@code Transactional} replace a response whose commit failed). A handler that must stream (SSE,
 * long downloads) calls {@link #stream()} to write straight to the client.
 */
public final class Ctx {
    static final int ABORT_INDEX = Integer.MAX_VALUE / 2;

    private final Request request;
    private final Response response;
    private final HttpServer server;
    private final String method;
    private final String path;
    private final String rawPath;
    private final String rawQuery;
    private final RequestBody body;
    private Map<String, List<String>> queryCache;

    private List<Handler> handlers = List.of();
    private int index = -1;
    private String fullPath = "";
    private Map<String, String> params = Map.of();
    private final Map<String, Object> attributes = new HashMap<>();
    private final List<Throwable> errors = new ArrayList<>();
    private final long arrived = System.nanoTime();

    private int status = 200;
    private boolean written;
    private final Headers responseHeaders = new Headers();
    private ByteArrayOutputStream out = new ByteArrayOutputStream();
    private CountingStream stream;
    private boolean closeConnection;

    Ctx(HttpServer server, Request request, Response response, String method, String path, String rawPath, String rawQuery) {
        this.server = server;
        this.request = request;
        this.response = response;
        this.method = method;
        this.path = path;
        this.rawPath = rawPath;
        this.rawQuery = rawQuery;
        this.body = new RequestBody(request);
    }

    // ---- chain -----------------------------------------------------------------------------------------------

    void start(List<Handler> chain, String fullPath, Map<String, String> params) throws Exception {
        this.handlers = chain;
        this.fullPath = fullPath;
        this.params = params;
        this.index = -1;
        next();
    }

    /** gin's {@code c.Next()}: runs the remaining handlers of the chain. */
    public void next() throws Exception {
        index++;
        while (index < handlers.size()) {
            handlers.get(index).handle(this);
            index++;
        }
    }

    /** gin's {@code c.Abort()}: the handlers after the current one do not run. */
    public void abort() {
        index = ABORT_INDEX;
    }

    public boolean isAborted() {
        return index >= ABORT_INDEX;
    }

    /** {@code c.AbortWithStatus}: status only, no body; the response counts as written. */
    public void abortWithStatus(int code) {
        status(code);
        writeHeaderNow();
        abort();
    }

    /** {@code c.AbortWithStatusJSON}. */
    public void abortWithStatusJson(int code, Object body) {
        abort();
        json(code, body);
    }

    /**
     * {@code c.AbortWithError(code, traceway.NewStackTraceErrorf(...))}: the status with an empty body; the error is
     * recorded on the request and logged.
     */
    public void abortWithError(int code, Throwable err) {
        abortWithStatus(code);
        error(err);
    }

    /** {@code c.Error(err)}: records a non-fatal error on the request. */
    public void error(Throwable err) {
        errors.add(err);
        server.logError(this, err);
    }

    public List<Throwable> errors() {
        return errors;
    }

    // ---- request ---------------------------------------------------------------------------------------------

    /** The time since the request arrived. */
    Duration elapsed() {
        return Duration.ofNanos(System.nanoTime() - arrived);
    }

    public String method() {
        return method;
    }

    /** {@code c.Request.URL.Path}: decoded. */
    public String path() {
        return path;
    }

    /** The path as it arrived on the wire. */
    public String rawPath() {
        return rawPath;
    }

    public String rawQuery() {
        return rawQuery;
    }

    /** {@code c.FullPath()}: the matched route pattern, {@code ""} for NoRoute. */
    public String fullPath() {
        return fullPath;
    }

    /** {@code c.Param}: {@code ""} when absent. A catch-all value starts with {@code /}. */
    public String param(String name) {
        return params.getOrDefault(name, "");
    }

    public Map<String, String> params() {
        return params;
    }

    public Map<String, List<String>> queryValues() {
        if (queryCache == null) {
            queryCache = GoUrl.parseQuery(rawQuery);
        }
        return queryCache;
    }

    /** {@code c.Query}: the first value, {@code ""} when absent. */
    public String query(String name) {
        List<String> v = queryValues().get(name);
        return v == null || v.isEmpty() ? "" : v.getFirst();
    }

    /** {@code c.GetQuery}: null when the key is absent. */
    public String queryOrNull(String name) {
        List<String> v = queryValues().get(name);
        return v == null || v.isEmpty() ? null : v.getFirst();
    }

    /** {@code c.DefaultQuery}. */
    public String query(String name, String fallback) {
        String v = queryOrNull(name);
        return v == null ? fallback : v;
    }

    public List<String> queryArray(String name) {
        List<String> v = queryValues().get(name);
        return v == null ? List.of() : v;
    }

    private Map<String, String> headerOverrides;

    /** {@code c.Request.Header.Set}: replaces a request header for the handlers after this one. */
    public void setRequestHeader(String name, String value) {
        if (headerOverrides == null) {
            headerOverrides = new HashMap<>();
        }
        headerOverrides.put(Headers.canonical(name), value);
    }

    /** {@code c.GetHeader}: the first value, {@code ""} when absent. */
    public String header(String name) {
        if (headerOverrides != null) {
            String o = headerOverrides.get(Headers.canonical(name));
            if (o != null) {
                return o;
            }
        }
        String v = request.getHeaders().get(name);
        return v == null ? "" : v;
    }

    /** Every value of a request header, in order. */
    public List<String> headerValues(String name) {
        List<String> out = new ArrayList<>();
        for (HttpField f : request.getHeaders()) {
            if (f.getName().equalsIgnoreCase(name)) {
                out.add(f.getValue());
            }
        }
        return out;
    }

    /** {@code c.ContentType()}: the media type without parameters. */
    public String contentType() {
        String ct = header("Content-Type");
        int semi = ct.indexOf(';');
        return (semi >= 0 ? ct.substring(0, semi) : ct).trim();
    }

    /** {@code c.Request.Host}. */
    public String host() {
        String h = request.getHeaders().get("Host");
        if (h == null) {
            h = request.getHttpURI().getAuthority();
        }
        return h == null ? "" : h;
    }

    /** {@code c.RemoteIP()}: the peer address in Go's format. */
    public String remoteIP() {
        return server.remoteIp(request);
    }

    public int remotePort() {
        return HttpServer.remotePort(request);
    }

    /** The HTTP version as in {@code r.Proto}, without its name: {@code 1.1}. */
    public String protocolVersion() {
        String version = request.getConnectionMetaData().getHttpVersion().asString();
        return version.substring(version.indexOf('/') + 1);
    }

    /** {@code c.ClientIP()} with the configured trusted proxies and platform header. */
    public String clientIP() {
        return server.clientIp(this);
    }

    /** Whether the request came in over TLS (always false: TLS terminates at the operator's proxy). */
    public boolean tls() {
        return request.isSecure();
    }

    Request jettyRequest() {
        return request;
    }

    // ---- body ------------------------------------------------------------------------------------------------

    public RequestBody requestBody() {
        return body;
    }

    /** True when the request carries no body ({@code http.NoBody}). */
    public boolean bodyEmpty() {
        return body.empty();
    }

    /** Reads (once) and returns the whole body, under the current limit and progress guard. */
    public byte[] body() throws IOException {
        return body.buffer();
    }

    /** A stream over the body for handlers that decode as they read. */
    public InputStream bodyStream() {
        return body.stream();
    }

    /** {@code http.MaxBytesReader(c.Writer, c.Request.Body, max)}. */
    public void limitBody(long max) {
        body.limit(max);
    }

    /** {@code middleware.GuardBodyRead(c, idle, total)}: a route's own body budget. */
    public void guardBody(Duration idle, Duration total) {
        body.guard(idle, total);
    }

    /**
     * {@code c.ShouldBindJSON}: decodes the body and validates the {@code binding} annotations. A body read failure
     * (413/408) is thrown as a {@link Binder.BindException} whose cause {@link BodyErrors#classify} recognises.
     */
    public <T> T bindJson(Class<T> type) throws Binder.BindException {
        byte[] data;
        try {
            data = body.bufferJson();
        } catch (IOException e) {
            throw new Binder.BindException(e.getMessage(), e);
        }
        return Binder.bindJson(data, type);
    }

    // ---- attributes -------------------------------------------------------------------------------------------

    public void set(String key, Object value) {
        attributes.put(key, value);
    }

    @SuppressWarnings("unchecked")
    public <T> T get(String key) {
        return (T) attributes.get(key);
    }

    @SuppressWarnings("unchecked")
    public <T> T computeIfAbsent(String key, Supplier<T> supplier) {
        return (T) attributes.computeIfAbsent(key, k -> supplier.get());
    }

    public boolean getBool(String key) {
        return Boolean.TRUE.equals(attributes.get(key));
    }

    // ---- response ---------------------------------------------------------------------------------------------

    /** {@code c.Status}: ignored once the response is written, as gin's writer does. */
    public void status(int code) {
        if (code > 0 && !written) {
            status = code;
        }
    }

    public int responseStatus() {
        return status;
    }

    /** {@code c.Writer.Written()}. */
    public boolean written() {
        return written;
    }

    /** {@code c.Writer.WriteHeaderNow()}: locks the status. */
    public void writeHeaderNow() {
        written = true;
    }

    /** {@code c.Header(name, value)}: sets, or deletes when value is empty. */
    public void header(String name, String value) {
        if (value == null || value.isEmpty()) {
            responseHeaders.del(name);
        } else {
            responseHeaders.set(name, value);
        }
    }

    public Headers responseHeaders() {
        return responseHeaders;
    }

    /** {@code c.JSON}: HTML-escaped compact JSON. */
    public void json(int code, Object value) {
        byte[] bytes = GoJson.encode(value);
        render(code, "application/json; charset=utf-8", bytes);
    }

    /** {@code c.String}. */
    public void string(int code, String text) {
        render(code, "text/plain; charset=utf-8", text.getBytes(StandardCharsets.UTF_8));
    }

    /** {@code c.Data}. */
    public void data(int code, String contentType, byte[] data) {
        render(code, contentType, data);
    }

    private void render(int code, String contentType, byte[] data) {
        status(code);
        if (!responseHeaders.has("Content-Type")) {
            responseHeaders.set("Content-Type", contentType);
        }
        if (!bodyAllowed(code)) {
            writeHeaderNow();
            return;
        }
        write(data);
    }

    static boolean bodyAllowed(int status) {
        return !((status >= 100 && status <= 199) || status == 204 || status == 304);
    }

    /** {@code c.Writer.Write}. */
    public void write(byte[] data) {
        writeHeaderNow();
        if (stream != null) {
            try {
                stream.write(data);
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            return;
        }
        out.writeBytes(data);
    }

    /** {@code c.Redirect} (and gin's trailing-slash redirect): Go's {@code http.Redirect}. */
    public void redirect(int code, String location) {
        String url = location;
        int schemeEnd = url.indexOf("://");
        boolean absolute = schemeEnd > 0 && url.substring(0, schemeEnd).chars().allMatch(ch -> Character.isLetterOrDigit(ch) || ch == '+' || ch == '-' || ch == '.');
        if (!absolute) {
            if (url.isEmpty() || url.charAt(0) != '/') {
                String olddir = path;
                int slash = olddir.lastIndexOf('/');
                olddir = slash >= 0 ? olddir.substring(0, slash + 1) : "/";
                url = olddir + url;
            }
            String query = "";
            int q = url.indexOf('?');
            if (q >= 0) {
                query = url.substring(q);
                url = url.substring(0, q);
            }
            boolean trailing = url.endsWith("/");
            url = GoUrl.cleanPath(url);
            if (trailing && !url.endsWith("/")) {
                url += "/";
            }
            url += query;
        }
        boolean hadContentType = responseHeaders.has("Content-Type");
        responseHeaders.set("Location", escapeNonAscii(url));
        if (!hadContentType && (method.equals("GET") || method.equals("HEAD"))) {
            responseHeaders.set("Content-Type", "text/html; charset=utf-8");
        }
        status(code);
        writeHeaderNow();
        if (!hadContentType && method.equals("GET")) {
            String text = "<a href=\"" + GoUrl.htmlEscape(url) + "\">" + StatusText.of(code) + "</a>.\n\n";
            out.writeBytes(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    /** {@code http.hexEscapeNonASCII}: a Location is ASCII, with lowercase escapes for the rest. */
    private static String escapeNonAscii(String s) {
        if (s.chars().allMatch(ch -> ch < 0x80)) {
            return s;
        }
        StringBuilder b = new StringBuilder(s.length() + 16);
        for (byte raw : s.getBytes(StandardCharsets.UTF_8)) {
            if (raw >= 0) {
                b.append((char) raw);
            } else {
                b.append('%').append(HexFormat.of().toHexDigits(raw));
            }
        }
        return b.toString();
    }

    /**
     * Switches to streaming: commits the status and headers now and returns a stream to the client. Only for
     * handlers outside {@code Transactional}; nothing is compressed.
     */
    public OutputStream stream() throws IOException {
        if (stream == null) {
            written = true;
            server.commitStreaming(this);
            stream = new CountingStream(Content.Sink.asOutputStream(response));
        }
        return stream;
    }

    /** Lifts the connection idle timeout for a long-lived handler (an SSE stream, a long poll). */
    public void disableIdleTimeout() {
        request.getConnectionMetaData().getConnection().getEndPoint().setIdleTimeout(0);
    }

    /** {@code c.Writer.Size()}: the body bytes written so far. */
    public long responseSize() {
        return stream == null ? out.size() : stream.count;
    }

    private static final class CountingStream extends FilterOutputStream {
        private long count;

        CountingStream(OutputStream out) {
            super(out);
        }

        @Override
        public void write(int b) throws IOException {
            out.write(b);
            count++;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            out.write(b, off, len);
            count += len;
        }
    }

    /**
     * Whether the client closed the connection, for a handler that waits before it does something for the client. Asks
     * the socket, since Jetty only notices while it reads. Call it after the body was read. A byte that arrives now is a
     * pipelined request; it is lost, so the connection closes after this answer and the client sends it again.
     */
    public boolean clientGone() {
        if (!(request.getConnectionMetaData().getConnection().getEndPoint() instanceof SocketChannelEndPoint endPoint)) {
            return false;
        }
        try {
            int read = endPoint.getChannel().read(ByteBuffer.allocate(1));
            if (read > 0) {
                closeConnection();
            }
            return read < 0;
        } catch (IOException e) {
            return true;
        }
    }

    boolean streaming() {
        return stream != null;
    }

    /** True once {@link #stream()} committed the response. */
    public boolean streamingStarted() {
        return stream != null;
    }

    OutputStream streamOrNull() {
        return stream;
    }

    /** The response body written so far (not for streamed responses). */
    public byte[] bufferedBody() {
        return out.toByteArray();
    }

    /** Replaces the buffered response body (for middleware that rewrites error answers). */
    public void replaceResponseBody(byte[] data) {
        out = new ByteArrayOutputStream();
        out.writeBytes(data);
        written = true;
    }

    /** Close the connection after this response (Go does after a body read failure). */
    public void closeConnection() {
        closeConnection = true;
    }

    boolean shouldClose() {
        return closeConnection || body.tooLarge();
    }

    Response jettyResponse() {
        return response;
    }

    // ---- snapshots for Transactional --------------------------------------------------------------------------

    /** The response state before a handler ran, to restore when its response is discarded. */
    public record Snapshot(int status, boolean written, Headers headers) {}

    public Snapshot snapshot() {
        return new Snapshot(status, written, responseHeaders.copy());
    }

    /**
     * Drops the buffered response and restores the headers as they were in {@code snapshot}, so a Content-Type or
     * Location meant for the discarded response does not ride out on its replacement.
     */
    public void discard(Snapshot snapshot) {
        status = snapshot.status();
        written = snapshot.written();
        responseHeaders.replaceWith(snapshot.headers());
        out = new ByteArrayOutputStream();
    }

    /** Request headers in Go's canonical form, for logging and forwarding. */
    public Map<String, List<String>> requestHeaders() {
        Map<String, List<String>> m = new LinkedHashMap<>();
        for (HttpField f : request.getHeaders()) {
            m.computeIfAbsent(Headers.canonical(f.getName()), k -> new ArrayList<>()).add(f.getValue());
        }
        return m;
    }
}
