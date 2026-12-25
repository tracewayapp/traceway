package com.tracewayapp.traceway.net;

import com.tracewayapp.traceway.net.Headers;
import com.tracewayapp.traceway.util.Quoting;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.Set;

/**
 * Go's {@code http.Client} over HTTP/1.1, one connection per request: its redirect rules, proxy variables, certificate
 * checks and error texts, which users read in monitor results and delivery logs. The caller bounds a call with the
 * {@link CallContext} it passes.
 */
public final class HttpClient {
    private static final int MAX_REDIRECTS = 10;
    private static final Set<String> SENSITIVE = Set.of("Authorization", "Www-Authenticate", "Cookie", "Cookie2",
            "Proxy-Authorization", "Proxy-Authenticate");
    private static final Set<String> BODY_HEADERS =
            Set.of("Content-Encoding", "Content-Language", "Content-Location", "Content-Type");

    /**
     * How a client connects.
     *
     * @param dialer  how connections are opened ({@code Netguard.GUARDED} refuses private addresses)
     * @param proxies the proxy variables, or null to always connect directly; a guarded dialer must not be combined
     *                with proxies, since it would check the proxy's address and not the destination's
     * @param host    a Host header other than the URL's, or null
     */
    public record Options(boolean followRedirects, boolean skipTlsVerify, Dialer dialer, ProxyEnv proxies, HostOverride host) {
        /** {@code http.DefaultClient}: follows redirects, honors the proxy variables. */
        public static final Options DEFAULT = new Options(true, false, Dialer.DIRECT, ProxyEnv.process(), null);

        public Options withRedirects(boolean follow) {
            return new Options(follow, skipTlsVerify, dialer, proxies, host);
        }

        public Options withoutTlsVerification(boolean skip) {
            return new Options(followRedirects, skip, dialer, proxies, host);
        }

        public Options withDialer(Dialer other) {
            return new Options(followRedirects, skipTlsVerify, other, proxies, host);
        }

        /** Dials directly through {@code guard}, without proxies. */
        public Options guardedBy(Dialer guard) {
            return new Options(followRedirects, skipTlsVerify, guard, null, host);
        }

        public Options withHost(HostOverride override) {
            return new Options(followRedirects, skipTlsVerify, dialer, proxies, override);
        }
    }

    /** {@code body} is empty for a request without one. */
    public record Request(String method, Url url, Headers headers, byte[] body) {
        /** {@code http.NewRequest}: throws {@code net/http: invalid method "…"} or the URL's parse error. */
        public static Request of(String method, String url, byte[] body) throws NetException {
            if (!HttpWire.token(method)) {
                throw new NetException("net/http: invalid method " + Quoting.quote(method));
            }
            try {
                return new Request(method, Url.parse(url), new Headers(), body == null ? new byte[0] : body);
            } catch (Url.ParseException e) {
                throw new NetException(e.getMessage(), e);
            }
        }
    }

    /** A response whose body is still on the wire; closing it closes the connection. */
    public record Response(Url url, int status, Headers headers, X509Certificate peer, InputStream body)
            implements AutoCloseable {
        @Override
        public void close() {
            CallContext.closeQuietly(body);
        }
    }

    /** {@code *url.Error}: {@code Get "http://…": cause}. */
    public static final class RequestException extends IOException {
        private final String reason;

        RequestException(String method, String url, NetException cause) {
            super(title(method) + " " + Quoting.quote(url) + ": " + cause.getMessage(), cause);
            this.reason = cause.getMessage();
        }

        /** The cause alone, without the method and the URL. */
        public String reason() {
            return reason;
        }

        private static String title(String method) {
            return method.charAt(0) + method.substring(1).toLowerCase(java.util.Locale.ROOT);
        }
    }

    private final Options options;

    public HttpClient(Options options) {
        this.options = options;
    }

    /** {@code Client.Do}. */
    public Response send(CallContext ctx, Request first) throws RequestException {
        HttpTransport transport = new HttpTransport(ctx, options);
        Request request = first;
        boolean stripSensitive = false;
        boolean stripBody = false;
        for (int hop = 1; ; hop++) {
            Response response;
            try {
                response = transport.roundTrip(withUrlCredentials(request));
            } catch (NetException e) {
                throw new RequestException(first.method(), request.url().withoutPassword(), e);
            }
            int status = response.status();
            boolean redirect = status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
            String location = response.headers().get("Location");
            if (!redirect || !options.followRedirects() || location.isEmpty()) {
                if (redirect && !options.followRedirects() && !location.isEmpty()) {
                    requireLocation(first, request, response, location);
                }
                return response;
            }
            Url next = requireLocation(first, request, response, location);
            boolean keepsMethod = status == 307 || status == 308;
            stripBody |= !keepsMethod;
            String method = keepsMethod || request.method().equals("HEAD") || request.method().equals("GET")
                    ? request.method() : "GET";
            stripSensitive |= !first.url().host().equals(next.host()) && !mayCarryCredentials(first.url(), next);
            Headers headers = copied(first.headers(), stripSensitive, stripBody);
            String referer = referer(request.url(), next, headers.get("Referer"));
            if (!referer.isEmpty()) {
                headers.set("Referer", referer);
            }
            response.close();
            if (hop == MAX_REDIRECTS) {
                throw new RequestException(first.method(), location, new NetException("stopped after 10 redirects"));
            }
            request = new Request(method, next, headers, stripBody ? new byte[0] : first.body());
        }
    }

    private static Url requireLocation(Request first, Request current, Response response, String location)
            throws RequestException {
        try {
            return current.url().resolve(location);
        } catch (Url.ParseException e) {
            response.close();
            throw new RequestException(first.method(), current.url().withoutPassword(), new NetException(
                    "failed to parse Location header " + Quoting.quote(location) + ": " + e.getMessage(), e));
        }
    }

    private static Request withUrlCredentials(Request r) {
        Url.User user = r.url().user();
        if (user == null || !r.headers().get("Authorization").isEmpty()) {
            return r;
        }
        Headers headers = r.headers().copy();
        String password = user.password() == null ? "" : user.password();
        headers.set("Authorization", "Basic "
                + Base64.getEncoder().encodeToString((user.name() + ":" + password).getBytes(StandardCharsets.UTF_8)));
        return new Request(r.method(), r.url(), headers, r.body());
    }

    private static Headers copied(Headers from, boolean stripSensitive, boolean stripBody) {
        Headers to = new Headers();
        from.asMap().forEach((name, values) -> {
            boolean stripped = stripSensitive && SENSITIVE.contains(name) || stripBody && BODY_HEADERS.contains(name);
            if (!stripped) {
                values.forEach(v -> to.add(name, v));
            }
        });
        return to;
    }

    /** {@code shouldCopyHeaderOnRedirect}: the same host or one of its subdomains. */
    private static boolean mayCarryCredentials(Url initial, Url dest) {
        String from = Idna.toAscii(initial.hostname());
        String to = Idna.toAscii(dest.hostname());
        if (from == null || to == null) {
            return false;
        }
        from = Url.lowerAscii(from);
        to = Url.lowerAscii(to);
        boolean address = to.indexOf(':') >= 0 || to.indexOf('%') >= 0;
        return to.equals(from) || !address && to.endsWith("." + from);
    }

    private static String referer(Url last, Url next, String explicit) {
        if (last.scheme().equals("https") && next.scheme().equals("http")) {
            return "";
        }
        return explicit.isEmpty() ? last.withoutUser() : explicit;
    }
}
