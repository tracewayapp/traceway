package com.tracewayapp.traceway.alerting;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

final class JdkClient implements Outbound.Client {
    @Override
    public Outbound.Response send(String method, String url, Map<String, String> headers, byte[] body, Duration timeout,
                                  boolean followRedirects) throws Outbound.RequestException {
        try (HttpClient c = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(timeout)
                .followRedirects(followRedirects ? HttpClient.Redirect.NORMAL : HttpClient.Redirect.NEVER).build()) {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(timeout)
                    .method(method, HttpRequest.BodyPublishers.ofByteArray(body));
            headers.forEach(b::header);
            HttpResponse<byte[]> r = c.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
            return new Outbound.Response(r.statusCode(), r.headers().firstValue("Location").orElse(null), r.body());
        } catch (Exception e) {
            String cause = e.getMessage() == null ? e.toString() : e.getMessage();
            throw new Outbound.RequestException(cause, method.charAt(0) + method.substring(1).toLowerCase() + " \"" + url + "\": " + cause);
        }
    }
}
