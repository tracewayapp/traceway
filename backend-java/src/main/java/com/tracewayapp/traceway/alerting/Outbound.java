package com.tracewayapp.traceway.alerting;

import java.time.Duration;
import java.util.Map;

/** The HTTP client of the channel adapters: Go's default client with its proxy, TLS roots and error texts. */
final class Outbound {
    private Outbound() {}

    record Response(int status, String location, byte[] body) {}

    /** A transport failure; {@code getMessage()} is the cause, {@link #full} names the method and URL as *url.Error does. */
    static final class RequestException extends Exception {
        final String full;

        RequestException(String cause, String full) {
            super(cause);
            this.full = full;
        }
    }

    interface Client {
        Response send(String method, String url, Map<String, String> headers, byte[] body, Duration timeout,
                      boolean followRedirects) throws RequestException;
    }

    static volatile Client client = new JdkClient();

    static Response post(String url, Map<String, String> headers, byte[] body) throws RequestException {
        return client.send("POST", url, headers, body, Duration.ofSeconds(10), true);
    }
}
