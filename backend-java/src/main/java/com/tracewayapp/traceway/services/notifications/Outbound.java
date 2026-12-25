package com.tracewayapp.traceway.services.notifications;

import com.tracewayapp.traceway.net.CallContext;
import com.tracewayapp.traceway.net.HostOverride;
import com.tracewayapp.traceway.net.HttpClient;
import com.tracewayapp.traceway.net.NetException;
import com.tracewayapp.traceway.net.Url;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Duration;
import java.util.Map;

/** The requests of the channel adapters. */
final class Outbound {
    private Outbound() {}

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final int MAX_BODY = 64 << 10;

    static final HttpClient DEFAULT = new HttpClient(HttpClient.Options.DEFAULT);
    static final HttpClient WITHOUT_REDIRECTS = new HttpClient(HttpClient.Options.DEFAULT.withRedirects(false));

    static HttpClient withoutRedirects(HostOverride host) {
        return new HttpClient(HttpClient.Options.DEFAULT.withRedirects(false).withHost(host));
    }

    /** {@code body} holds the first 64 KiB. */
    record Response(int status, Url url, String location, byte[] body) {}

    /** The request could not be made; {@code full} repeats the URL, which may be a credential. */
    static final class FailedException extends Exception {
        final String full;

        FailedException(HttpClient.RequestException e, String suffix) {
            super(e.reason() + suffix, e);
            this.full = e.getMessage() + suffix;
        }
    }

    /** @throws NetException when the URL or the method cannot make a request */
    static Response post(String url, Map<String, String> headers, byte[] body) throws FailedException, NetException {
        try (CallContext ctx = CallContext.withTimeout(TIMEOUT)) {
            return send(DEFAULT, ctx, "POST", url, headers, body);
        } catch (HttpClient.RequestException e) {
            boolean timedOut = CallContext.DEADLINE_EXCEEDED.equals(e.reason());
            throw new FailedException(e, timedOut ? " (Client.Timeout exceeded while awaiting headers)" : "");
        }
    }

    static Response send(HttpClient client, CallContext ctx, String method, String url, Map<String, String> headers,
                         byte[] body) throws HttpClient.RequestException, NetException {
        HttpClient.Request request = HttpClient.Request.of(method, url, body);
        headers.forEach(request.headers()::set);
        try (HttpClient.Response r = client.send(ctx, request)) {
            byte[] start = new byte[0];
            try (InputStream in = r.body()) {
                start = in.readNBytes(MAX_BODY);
                in.transferTo(OutputStream.nullOutputStream());
            } catch (IOException e) {
                // The status decides; a body cut short only shortens the reason shown.
            }
            return new Response(r.status(), r.url(), r.headers().get("Location"), start);
        }
    }
}
