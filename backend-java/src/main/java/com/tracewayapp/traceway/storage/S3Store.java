package com.tracewayapp.traceway.storage;

import com.tracewayapp.traceway.net.CallContext;
import com.tracewayapp.traceway.net.Dialer;
import com.tracewayapp.traceway.net.Headers;
import com.tracewayapp.traceway.net.HttpClient;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Objects in an S3 bucket, or a compatible service when an endpoint is set (then addressed by path). */
final class S3Store implements ObjectStore {
    /** The AWS SDK has no limit at all: a large object on a slow line is not an error. This one ends a call nobody answers. */
    private static final Duration ATTEMPT_TIMEOUT = Duration.ofMinutes(10);
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(30);
    private static final int ATTEMPTS = 3;
    private static final Pattern ERROR_CODE = Pattern.compile("<Code>([^<]*)</Code>");

    private record Answer(int status, byte[] body) {
        String errorCode() {
            Matcher m = ERROR_CODE.matcher(new String(body, StandardCharsets.UTF_8));
            return m.find() ? m.group(1) : String.valueOf(status);
        }

        boolean notFound() {
            return switch (errorCode()) {
                case "NoSuchKey", "NotFound", "404" -> true;
                default -> false;
            };
        }

        IOException failure() {
            return new IOException("https response error StatusCode: " + status + ", api error " + errorCode());
        }
    }

    private final String prefix;
    private final String region;
    private final AwsCredentials credentials;
    private final HttpClient client;
    /** By when every call has to be over, on the clock of {@link System#nanoTime}; null for no such limit. */
    private final Long deadline;

    S3Store(String bucket, String region, String endpoint, AwsCredentials credentials) {
        this.region = region;
        this.credentials = credentials;
        client = new HttpClient(HttpClient.Options.DEFAULT.withRedirects(false)
                .withDialer(Dialer.connectingWithin(CONNECT_TIMEOUT)));
        deadline = null;
        if (!endpoint.isEmpty()) {
            prefix = endpoint.replaceFirst("/+$", "") + "/" + escape(bucket) + "/";
        } else if (bucket.indexOf('.') >= 0) {
            // The wildcard certificate of the virtual host does not cover a bucket name with dots.
            prefix = "https://s3." + region + ".amazonaws.com/" + escape(bucket) + "/";
        } else {
            prefix = "https://" + bucket + ".s3." + region + ".amazonaws.com/";
        }
    }

    private S3Store(S3Store store, Duration limit) {
        prefix = store.prefix;
        region = store.region;
        credentials = store.credentials;
        client = store.client;
        deadline = System.nanoTime() + limit.toNanos();
    }

    @Override
    public ObjectStore within(Duration limit) {
        return new S3Store(this, limit);
    }

    /** How long the next attempt may take; zero when no time is left. */
    private Duration attemptTimeout() {
        if (deadline == null) {
            return ATTEMPT_TIMEOUT;
        }
        long left = Math.max(0, deadline - System.nanoTime());
        return left < ATTEMPT_TIMEOUT.toNanos() ? Duration.ofNanos(left) : ATTEMPT_TIMEOUT;
    }

    @Override
    public void write(String key, byte[] data) throws IOException {
        Headers headers = new Headers();
        headers.set("Content-Type", "application/json");
        try {
            Answer a = send("PUT", key, headers, data);
            if (a.status() / 100 != 2) {
                throw a.failure();
            }
        } catch (IOException e) {
            throw new IOException("failed to put object " + key + ": " + e.getMessage(), e);
        }
    }

    @Override
    public byte[] read(String key) throws IOException {
        Answer a;
        try {
            a = send("GET", key, new Headers(), new byte[0]);
            if (a.status() / 100 != 2 && !a.notFound()) {
                throw a.failure();
            }
        } catch (IOException e) {
            throw new IOException("failed to get object " + key + ": " + e.getMessage(), e);
        }
        if (a.status() / 100 != 2) {
            throw new NotFoundException();
        }
        return a.body();
    }

    @Override
    public void delete(String key) throws IOException {
        try {
            Answer a = send("DELETE", key, new Headers(), new byte[0]);
            if (a.status() / 100 != 2 && !a.notFound()) {
                throw a.failure();
            }
        } catch (IOException e) {
            throw new IOException("failed to delete object " + key + ": " + e.getMessage(), e);
        }
    }

    /** The AWS SDK's standard retry: three attempts for connection failures, throttling and server errors. */
    private Answer send(String method, String key, Headers headers, byte[] body) throws IOException {
        for (int attempt = 1; ; attempt++) {
            try {
                Answer a = attempt(method, key, headers, body);
                boolean transientError = a.status() == 429 || a.status() >= 500 && a.status() != 501;
                if (!transientError || attempt == ATTEMPTS || attemptTimeout().isZero()) {
                    return a;
                }
            } catch (HttpClient.RequestException e) {
                if (attempt == ATTEMPTS || attemptTimeout().isZero()) {
                    throw e;
                }
            }
            try {
                Thread.sleep(Duration.ofMillis((long) (Math.random() * (100L << attempt))));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted", e);
            }
        }
    }

    private Answer attempt(String method, String key, Headers headers, byte[] body) throws IOException {
        HttpClient.Request request = HttpClient.Request.of(method, prefix + escape(key), body);
        request.headers().replaceWith(headers);
        // Asked for as stored: a signed transfer must not be decoded on the way.
        request.headers().set("Accept-Encoding", "identity");
        AwsSignature.sign(request, credentials.get(), region, Instant.now());
        try (CallContext ctx = CallContext.withTimeout(attemptTimeout());
             HttpClient.Response response = client.send(ctx, request)) {
            return new Answer(response.status(), response.body().readAllBytes());
        }
    }

    /** RFC 3986 encoding of a key, slashes kept: what S3 signs. */
    static String escape(String key) {
        StringBuilder b = new StringBuilder();
        for (byte raw : key.getBytes(StandardCharsets.UTF_8)) {
            int c = raw & 0xff;
            boolean plain = c >= '0' && c <= '9' || c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || "-_.~/".indexOf(c) >= 0;
            if (plain) {
                b.append((char) c);
            } else {
                b.append(String.format("%%%02X", c));
            }
        }
        return b.toString();
    }
}
