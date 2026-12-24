package com.tracewayapp.traceway.mcp.protocol;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.Nullable;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.mcp.json.GoInt;
import com.tracewayapp.traceway.mcp.json.GoStruct;
import com.tracewayapp.traceway.mcp.json.JsonReadException;
import com.tracewayapp.traceway.mcp.json.RawJson;
import com.tracewayapp.traceway.mcp.json.SegmentJson;

import com.tracewayapp.traceway.util.GoQuote;
import java.util.List;

/** JSON-RPC 2.0 as Go's MCP SDK reads and writes it, down to the texts of its errors. */
final class Messages {
    private Messages() {}

    /** One POST body: a single message, or a batch of them. */
    record Body(List<Message> messages, boolean batch) {}

    sealed interface Message {}

    /**
     * @param id     a String or Long, null for a notification
     * @param params null when the member is missing
     */
    record Request(Object id, String method, RawJson params) implements Message {
        boolean call() {
            return id != null;
        }

        boolean withoutParams() {
            return params == null || params.isNull();
        }
    }

    /** An answer to a request of the server, which sends none. */
    record Reply() implements Message {}

    /** Why a body holds no messages. */
    static final class MalformedException extends Exception {
        MalformedException(String message) {
            super(message, null, false, false);
        }
    }

    @GoStruct("jsonrpc2.wireDecode")
    private record Wire(String jsonrpc, @Nullable RawJson id, @Nullable RawJson method, @Nullable RawJson params,
            @Nullable RawJson result, @Nullable WireError error) {}

    @GoStruct("jsonrpc2.WireError")
    private record WireError(@GoInt(GoInt.Width.INT64) long code, String message, @Nullable RawJson data) {}

    static Body read(byte[] body) throws MalformedException {
        SegmentJson document;
        try {
            document = SegmentJson.read(body);
        } catch (JsonReadException e) {
            throw unreadable(e);
        }
        List<RawJson> batch = document.elements();
        if (document.raw().isNull() || batch != null && batch.isEmpty()) {
            throw new MalformedException("empty batch");
        }
        if (batch == null) {
            return new Body(List.of(message(document.raw().bytes())), false);
        }
        Message[] messages = new Message[batch.size()];
        for (int i = 0; i < messages.length; i++) {
            messages[i] = message(batch.get(i).bytes());
        }
        return new Body(List.of(messages), true);
    }

    private static MalformedException unreadable(JsonReadException e) {
        return new MalformedException("unmarshaling jsonrpc message: " + e.getMessage());
    }

    private static Message message(byte[] json) throws MalformedException {
        try {
            Wire wire = SegmentJson.decode(json, Wire.class);
            String version = wire == null ? "" : wire.jsonrpc;
            if (!version.equals("2.0")) {
                throw new MalformedException("invalid message version tag " + GoQuote.quote(version) + "; expected \"2.0\"");
            }
            Object id = wire.id == null || wire.id.isNull() ? null : id(wire.id);
            if (wire.method != null) {
                String method = SegmentJson.decode(wire.method.bytes(), String.class);
                return new Request(id, method == null ? "" : method, wire.params);
            }
            if (id == null) {
                throw new MalformedException("invalid request");
            }
            return new Reply();
        } catch (JsonReadException e) {
            throw unreadable(e);
        }
    }

    private static Object id(RawJson raw) throws MalformedException, JsonReadException {
        String text = raw.text();
        return switch (text.charAt(0)) {
            case '"' -> SegmentJson.decode(raw.bytes(), String.class);
            case '{' -> throw new MalformedException("parse error: invalid ID type map[string]interface {}");
            case '[' -> throw new MalformedException("parse error: invalid ID type []interface {}");
            case 't', 'f' -> throw new MalformedException("parse error: invalid ID type bool");
            default -> number(text);
        };
    }

    /** Go keeps ids as int64: a fraction is cut off, and a float out of range converts to the lowest value. */
    private static Long number(String text) throws MalformedException {
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            double value = Double.parseDouble(text);
            if (Double.isInfinite(value)) {
                throw new MalformedException("parse error: invalid numeric ID " + GoQuote.quote(text));
            }
            return value >= -0x1p63 && value < 0x1p63 ? (long) value : Long.MIN_VALUE;
        }
    }

    // ---- writing ----------------------------------------------------------------------------------------------

    private record Result(String jsonrpc, Object id, Object result) {}

    private record Failure(String jsonrpc, @OmitEmpty @Nullable Object id, RpcException.Error error) {}

    private record Notification(String jsonrpc, String method, Object params) {}

    static byte[] result(Object id, Object result) {
        return encode(new Result("2.0", id, result));
    }

    static byte[] error(Object id, RpcException error) {
        return encode(new Failure("2.0", id, error.error()));
    }

    static byte[] notification(String method, Object params) {
        return encode(new Notification("2.0", method, params));
    }

    private static byte[] encode(Object message) {
        try {
            return GoJson.MAPPER_NO_HTML_ESCAPE.writeValueAsBytes(message);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
