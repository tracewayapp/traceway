package com.tracewayapp.traceway.services.sso;

import com.tracewayapp.traceway.json.Json;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;

/** Requests to identity providers and the JSON objects they answer. */
final class ProviderHttp {
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private ProviderHttp() {}

    static HttpRequest.Builder request(String url) throws SsoException {
        try {
            return HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30));
        } catch (IllegalArgumentException e) {
            throw new SsoException("invalid provider URL " + url, e);
        }
    }

    static HttpResponse<byte[]> send(HttpRequest request) throws SsoException {
        try {
            return CLIENT.send(request, HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException e) {
            throw new SsoException("request to " + request.uri().getHost() + " failed: " + e, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SsoException("request to " + request.uri().getHost() + " was interrupted", e);
        }
    }

    /** GETs a JSON document with a bearer token ({@code ""} for none); anything but 200 fails. */
    static byte[] get(String url, String bearer) throws SsoException {
        HttpRequest.Builder request = request(url);
        if (!bearer.isEmpty()) {
            request.header("Authorization", "Bearer " + bearer);
        }
        HttpResponse<byte[]> response = send(request.build());
        if (response.statusCode() != 200) {
            throw new SsoException(response.uri().getHost() + " answered " + response.statusCode());
        }
        return response.body();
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
