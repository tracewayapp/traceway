package com.tracewayapp.traceway.net;

import com.tracewayapp.traceway.http.Headers;
import com.tracewayapp.traceway.util.GoQuote;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.io.SequenceInputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipException;

/** One request on one connection: {@code http.Transport} with DisableKeepAlives, proxies and tunnels included. */
final class HttpTransport {
    private static final long MAX_HEADER_BYTES = 10 << 20;
    private static final long MAX_CONNECT_BYTES = 64 << 10;
    private static final String BROKEN = "net/http: HTTP/1.x transport connection broken: ";

    private final CallContext ctx;
    private final HttpClient.Options options;

    HttpTransport(CallContext ctx, HttpClient.Options options) {
        this.ctx = ctx;
        this.options = options;
    }

    /** An open connection to the server or to a plain proxy that takes the absolute URL. */
    private record Connection(Socket socket, X509Certificate peer, String proxyAuthorization, boolean absoluteUrl) {}

    HttpClient.Response roundTrip(HttpClient.Request request) throws NetException {
        Url url = request.url();
        HostOverride override = options.host();
        String host = override != null && override.appliesTo(url) ? override.host() : url.host();
        boolean overridden = !host.equals(url.host());
        Headers headers = request.headers().copy();
        try {
            validate(request);
            Url proxy = options.proxies() == null ? null : options.proxies().forUrl(url);
            boolean tunnel = overridden && proxy != null && url.scheme().equals("http") && !socks(proxy);
            Connection c = tunnel ? overrideTunnel(proxy, url, headers) : connect(proxy, url);
            return exchange(c, request, url, host, headers);
        } catch (NetException e) {
            throw ctx.failure() == null ? e : new NetException(ctx.failure(), e);
        }
    }

    private static void validate(HttpClient.Request request) throws NetException {
        Url url = request.url();
        boolean http = url.scheme().equals("http") || url.scheme().equals("https");
        String invalid = http ? HttpWire.invalidHeader(request.headers()) : null;
        if (invalid != null) {
            throw new NetException("net/http: invalid header " + invalid);
        }
        if (!http) {
            throw new NetException("unsupported protocol scheme " + GoQuote.quote(url.scheme()));
        }
        if (url.host().isEmpty()) {
            throw new NetException("http: no Host in request URL");
        }
    }

    // ---- connecting ------------------------------------------------------------------------------------------

    private static boolean socks(Url proxy) {
        return proxy.scheme().equals("socks5") || proxy.scheme().equals("socks5h");
    }

    /** {@code canonicalAddr}. */
    private static HostPort address(Url url) {
        String ascii = Idna.toAscii(url.hostname());
        String port = !url.port().isEmpty() ? url.port() : switch (url.scheme()) {
            case "http" -> "80";
            case "https" -> "443";
            case "socks5", "socks5h" -> "1080";
            default -> "";
        };
        return new HostPort(ascii == null ? url.hostname() : ascii, port);
    }

    private static String basic(Url.User user) {
        String password = user.password() == null ? "" : user.password();
        return "Basic " + Base64.getEncoder().encodeToString((user.name() + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    private Connection connect(Url proxy, Url url) throws NetException {
        boolean https = url.scheme().equals("https");
        HostPort target = address(url);
        if (proxy == null) {
            Socket socket = options.dialer().dial(ctx, target);
            return https ? secure(socket, target.host()) : new Connection(socket, null, null, false);
        }
        Socket socket;
        try {
            socket = options.dialer().dial(ctx, address(proxy));
            if (proxy.scheme().equals("https")) {
                socket = Tls.handshake(ctx, socket, address(proxy).host(), new Tls.Config(options.skipTlsVerify(), List.of())).socket();
            }
        } catch (NetException e) {
            throw new NetException("proxyconnect tcp: " + e.getMessage(), e);
        }
        if (socks(proxy)) {
            closingOnFailure(socket, s -> Socks5.connect(s, proxy.user(), target));
        } else if (https) {
            closingOnFailure(socket, s -> tunnel(s, target, proxy.user() == null ? null : basic(proxy.user())));
        } else {
            return new Connection(socket, null, proxy.user() == null ? null : basic(proxy.user()), true);
        }
        return https ? secure(socket, target.host()) : new Connection(socket, null, null, false);
    }

    private Connection secure(Socket socket, String serverName) throws NetException {
        try {
            Tls.Connection tls = Tls.handshake(ctx, socket, serverName, new Tls.Config(options.skipTlsVerify(), List.of()));
            return new Connection(tls.socket(), tls.peer(), null, false);
        } catch (NetException e) {
            throw Tls.answeredInPlainHttp(e, socket)
                    ? new NetException("http: server gave HTTP response to HTTPS client", e) : e;
        }
    }

    private interface Step {
        void run(Socket socket) throws NetException;
    }

    private static void closingOnFailure(Socket socket, Step step) throws NetException {
        try {
            step.run(socket);
        } catch (NetException e) {
            CallContext.closeQuietly(socket);
            throw e;
        }
    }

    private static void tunnel(Socket socket, HostPort target, String authorization) throws NetException {
        try {
            HttpWire.Head head = connectRequest(socket, target, authorization, MAX_HEADER_BYTES);
            if (head.code() != 200) {
                int space = head.status().indexOf(' ');
                throw new NetException(space < 0 ? "unknown status code" : head.status().substring(space + 1));
            }
        } catch (IOException e) {
            throw new NetException(NetException.text(e), e);
        }
    }

    private static HttpWire.Head connectRequest(Socket socket, HostPort target, String authorization, long limit)
            throws IOException {
        Headers headers = new Headers();
        if (authorization != null && !authorization.isEmpty()) {
            headers.set("Proxy-Authorization", authorization);
        }
        socket.getOutputStream().write(HttpWire.request("CONNECT", target.toString(), target.toString(), headers,
                new Headers(), new byte[0]));
        HttpWire.Reader in = HttpWire.Reader.of(socket.getInputStream(), limit, null);
        HttpWire.Head head = HttpWire.readHead(in);
        HttpWire.body(in, head, "CONNECT");
        return head;
    }

    /**
     * {@code dialProbeTunnel}: net/http would put an overridden Host into the absolute URL a forward proxy gets, so the
     * request goes through a CONNECT tunnel to the URL's address and the override reaches the site alone.
     */
    private Connection overrideTunnel(Url proxy, Url url, Headers headers) throws NetException {
        String authorization = proxy.user() != null ? basic(proxy.user()) : headers.get("Proxy-Authorization");
        headers.del("Proxy-Authorization");
        boolean https = proxy.scheme().equals("https");
        if (!https && !proxy.scheme().equals("http")) {
            throw new NetException("unsupported proxy scheme " + GoQuote.quote(proxy.scheme()) + " for a custom Host header");
        }
        HostPort target = address(url);
        Socket socket;
        try {
            socket = options.dialer().dial(ctx, HostOverride.address(proxy));
            if (https) {
                socket = Tls.handshake(ctx, socket, HostOverride.hostname(proxy),
                        new Tls.Config(options.skipTlsVerify(), List.of("http/1.1"))).socket();
            }
        } catch (NetException e) {
            throw new NetException("dial proxy: " + e.getMessage(), e);
        }
        closingOnFailure(socket, s -> {
            HttpWire.Head head;
            try {
                head = connectRequest(s, target, authorization, MAX_CONNECT_BYTES);
            } catch (IOException e) {
                throw new NetException("read proxy CONNECT response: " + NetException.text(e), e);
            }
            if (head.code() != 200) {
                throw new NetException("proxy rejected CONNECT to " + target + " for the custom Host header (HTTP "
                        + head.code() + ")");
            }
        });
        return new Connection(socket, null, null, false);
    }

    // ---- exchange --------------------------------------------------------------------------------------------

    /** Sends the request while the response is awaited, so an answer that comes before the body is read counts. */
    private static final class Writer {
        private volatile IOException failure;

        Writer(Socket socket, byte[] bytes) {
            Thread.startVirtualThread(() -> {
                try {
                    var out = socket.getOutputStream();
                    out.write(bytes);
                    out.flush();
                } catch (IOException e) {
                    failure = e;
                }
            });
        }
    }

    private HttpClient.Response exchange(Connection c, HttpClient.Request request, Url url, String host, Headers headers)
            throws NetException {
        String method = request.method();
        Headers extra = new Headers();
        boolean addedGzip = headers.get("Accept-Encoding").isEmpty() && headers.get("Range").isEmpty() && !method.equals("HEAD");
        if (addedGzip) {
            extra.set("Accept-Encoding", "gzip");
        }
        boolean upgrades = !headers.get("Upgrade").isEmpty() && hasToken(headers.values("Connection"), "upgrade");
        if (!hasToken(headers.values("Connection"), "close") && !upgrades) {
            extra.set("Connection", "close");
        }
        if (c.proxyAuthorization() != null) {
            extra.set("Proxy-Authorization", c.proxyAuthorization());
        }
        try {
            String hostHeader = hostHeader(host, c.absoluteUrl());
            String target = (c.absoluteUrl() ? url.scheme() + "://" + hostHeader : "") + url.requestUri();
            Writer writer = new Writer(c.socket(), HttpWire.request(method, target, hostHeader, headers, extra, request.body()));
            HttpWire.Reader in = HttpWire.Reader.of(c.socket().getInputStream(), MAX_HEADER_BYTES,
                    new NetException("net/http: server response headers exceeded " + MAX_HEADER_BYTES + " bytes; aborted"));
            HttpWire.Head head = awaitHead(in, writer);
            in.unlimit();
            boolean switched = head.code() == 101 && !head.headers().get("Upgrade").isEmpty();
            HttpWire.Body body = framed(in, head, method, switched);
            InputStream stream = body.stream();
            boolean gzipped = addedGzip && body.length() != 0 && head.headers().get("Content-Encoding").equalsIgnoreCase("gzip");
            if (gzipped) {
                head.headers().del("Content-Encoding");
                head.headers().del("Content-Length");
                stream = new Gunzip(stream);
            }
            return new HttpClient.Response(url, head.code(), head.headers(), c.peer(), new ResponseBody(stream, c.socket(), ctx));
        } catch (IOException e) {
            CallContext.closeQuietly(c.socket());
            throw e instanceof NetException n ? n : new NetException(NetException.text(e), e);
        }
    }

    private static String hostHeader(String host, boolean absoluteUrl) throws NetException {
        HostPort split = host.startsWith("[") ? null : HostPort.split(host);
        String name = split == null ? host : split.host();
        String ascii = Idna.toAscii(name);
        if (ascii == null) {
            throw new NetException(BROKEN + "idna: invalid label " + GoQuote.quote(name));
        }
        String header = split == null || split.port().isEmpty() ? ascii : ascii + ":" + split.port();
        if (!HttpWire.validHost(header)) {
            if (absoluteUrl) {
                throw new NetException(BROKEN + "http: invalid Host header");
            }
            return "";
        }
        int zone = header.startsWith("[") ? header.indexOf('%') : -1;
        int bracket = header.lastIndexOf(']');
        return zone > 0 && zone < bracket ? header.substring(0, zone) + header.substring(bracket) : header;
    }

    private static boolean hasToken(List<String> values, String token) {
        return values.stream().flatMap(v -> Arrays.stream(v.split(","))).anyMatch(v -> v.strip().equalsIgnoreCase(token));
    }

    private static HttpWire.Head awaitHead(HttpWire.Reader in, Writer writer) throws IOException {
        try {
            if (in.atEnd()) {
                throw new NetException("EOF");
            }
        } catch (IOException e) {
            if (writer.failure != null) {
                throw new NetException(BROKEN + NetException.text(writer.failure), writer.failure);
            }
            throw e;
        }
        try {
            HttpWire.Head head;
            do {
                head = HttpWire.readHead(in);
            } while (head.code() / 100 == 1 && head.code() != 101);
            return head;
        } catch (IOException e) {
            throw new NetException(BROKEN + NetException.text(e), e);
        }
    }

    private static HttpWire.Body framed(HttpWire.Reader in, HttpWire.Head head, String method, boolean switched)
            throws NetException {
        if (switched) {
            return new HttpWire.Body(in, -1);
        }
        try {
            return HttpWire.body(in, head, method);
        } catch (NetException e) {
            throw new NetException(BROKEN + e.getMessage(), e);
        }
    }

    /** The response body; its failures carry the context's reason once that ended the read. */
    private static final class ResponseBody extends InputStream {
        private final InputStream in;
        private final Socket socket;
        private final CallContext ctx;

        ResponseBody(InputStream in, Socket socket, CallContext ctx) {
            this.in = in;
            this.socket = socket;
            this.ctx = ctx;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            try {
                return in.read(b, off, len);
            } catch (IOException e) {
                throw new NetException(ctx.failure() != null ? ctx.failure() : NetException.text(e), e);
            }
        }

        @Override
        public void close() {
            CallContext.closeQuietly(socket);
        }
    }

    /** The transparent decompression of a body the transport asked for; nothing is read before the first read. */
    private static final class Gunzip extends InputStream {
        private final InputStream compressed;
        private InputStream plain;

        Gunzip(InputStream compressed) {
            this.compressed = compressed;
        }

        private InputStream open() throws IOException {
            PushbackInputStream in = new PushbackInputStream(compressed, 1);
            int first = in.read();
            if (first < 0) {
                return InputStream.nullInputStream();
            }
            in.unread(first);
            byte[] header = in.readNBytes(10);
            if (header.length < 10) {
                throw new EOFException();
            }
            if ((header[0] & 0xff) != 0x1f || (header[1] & 0xff) != 0x8b || header[2] != 8) {
                throw new NetException("gzip: invalid header");
            }
            return new GZIPInputStream(new SequenceInputStream(new ByteArrayInputStream(header), in));
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            try {
                if (plain == null) {
                    plain = open();
                }
                return plain.read(b, off, len);
            } catch (ZipException e) {
                String text = String.valueOf(e.getMessage());
                throw new NetException(text.contains("trailer") || text.contains("CRC") ? "gzip: invalid checksum"
                        : text.contains("GZIP") || text.contains("compression method") ? "gzip: invalid header"
                                : "flate: corrupt input", e);
            }
        }
    }
}
