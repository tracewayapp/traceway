package com.tracewayapp.traceway.services.sso;

import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.net.CallContext;
import com.tracewayapp.traceway.net.HttpClient;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;

/**
 * Requests to identity providers and the JSON objects they answer. A company's own provider is often behind a proxy or has a
 * certificate only its machines trust, so this goes through the client that knows both.
 */
final class ProviderHttp {
    private static final HttpClient CLIENT = new HttpClient(HttpClient.Options.DEFAULT);
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final int MAX_ANSWER = 16 << 20;

    private ProviderHttp() {}

    record Answer(int status, String contentType, byte[] body) {}

    static Answer send(String method, String url, Map<String, String> headers, String body) throws SsoException {
        String host = url;
        try (CallContext ctx = CallContext.withTimeout(TIMEOUT)) {
            HttpClient.Request request = HttpClient.Request.of(method, url, body.getBytes(StandardCharsets.UTF_8));
            host = request.url().host();
            headers.forEach(request.headers()::set);
            try (HttpClient.Response response = CLIENT.send(ctx, request)) {
                return new Answer(response.status(), response.headers().get("Content-Type"), response.body().readNBytes(MAX_ANSWER));
            }
        } catch (HttpClient.RequestException e) {
            // The whole message names the URL, which holds Google's access token.
            throw new SsoException("request to " + host + " failed: " + e.reason(), e);
        } catch (IOException e) {
            throw new SsoException("request to " + host + " failed: " + e.getMessage(), e);
        }
    }

    /** GETs a JSON document with a bearer token ({@code ""} for none); anything but 200 fails. */
    static byte[] get(String url, String bearer) throws SsoException {
        Answer answer = send("GET", url, bearer.isEmpty() ? Map.of() : Map.of("Authorization", "Bearer " + bearer), "");
        if (answer.status() != 200) {
            throw new SsoException("the provider answered " + answer.status());
        }
        return answer.body();
    }

    static Map<String, Object> object(byte[] json) throws SsoException {
        try {
            Map<String, Object> object = Json.decode(json, new TypeReference<Map<String, Object>>() {});
            if (object != null) {
                return object;
            }
        } catch (JacksonException e) {
            throw new SsoException("the provider's answer is not a JSON object: " + e.getMessage(), e);
        }
        throw new SsoException("the provider's answer is null");
    }

    /** The value when it is a string, else {@code ""}. */
    static String string(Map<String, Object> object, String key) {
        return object.get(key) instanceof String s ? s : "";
    }
}
