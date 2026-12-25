package com.tracewayapp.traceway.mcp.api;

import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.mcp.json.JsonReadException;
import com.tracewayapp.traceway.mcp.json.RawJson;
import com.tracewayapp.traceway.mcp.json.RecordShape;
import com.tracewayapp.traceway.mcp.json.SegmentJson;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** The HTTP API as one caller sees it: requests carry the bearer token the MCP request came with. */
public final class ApiClient {
    /** The host of request URLs, which only shows up in error texts. */
    private static final String ORIGIN = "http://traceway-mcp.internal";

    private final ApiTransport transport;
    private final String bearer;

    public ApiClient(ApiTransport transport, String bearer) {
        this.transport = transport;
        this.bearer = bearer;
    }

    public <T> T get(String path, Class<T> type) throws ApiException {
        return read(call("GET", path, null), type);
    }

    public <T> T post(String path, Object body, Class<T> type) throws ApiException {
        return read(call("POST", path, body), type);
    }

    /** Reads an answer that is an array. */
    public <T> List<T> list(String path, Class<T> element) throws ApiException {
        try {
            List<RawJson> items = SegmentJson.read(call("GET", path, null)).elements();
            List<T> answer = new ArrayList<>();
            for (RawJson item : items == null ? List.<RawJson>of() : items) {
                answer.add(SegmentJson.decode(item.bytes(), element));
            }
            return answer;
        } catch (JsonReadException e) {
            throw unreadable(e);
        }
    }

    /** Sends a request whose answer does not matter beyond its status. */
    public void send(String method, String path, Object body) throws ApiException {
        call(method, path, body);
    }

    /** An answer passed on as it is, decoded into maps, lists and doubles; one that is not an object goes under {@code data}. */
    public Map<String, Object> raw(String method, String path, Object body) throws ApiException {
        Object answer = read(call(method, path, body), Object.class);
        if (answer instanceof Map<?, ?> object) {
            @SuppressWarnings("unchecked")
            Map<String, Object> fields = (Map<String, Object>) object;
            return fields;
        }
        return Collections.singletonMap("data", answer);
    }

    private static <T> T read(byte[] body, Class<T> type) throws ApiException {
        try {
            T answer = SegmentJson.decode(body, type);
            return answer == null && type.isRecord() ? RecordShape.zeroValue(type) : answer;
        } catch (JsonReadException e) {
            throw unreadable(e);
        }
    }

    private static ApiException unreadable(JsonReadException e) {
        return ApiException.internal("decoding response: " + e.getMessage());
    }

    private byte[] call(String method, String path, Object body) throws ApiException {
        ApiTransport.Response response;
        try {
            response = transport.send(new ApiTransport.Request(method, path, bearer, body == null ? null : Json.encode(body)));
        } catch (IOException e) {
            throw ApiException.unreachable(method.charAt(0) + method.substring(1).toLowerCase(Locale.ROOT)
                    + " \"" + ORIGIN + path + "\": " + e.getMessage());
        }
        if (response.status() < 200 || response.status() >= 300) {
            throw ApiException.of(response);
        }
        return response.body();
    }
}
