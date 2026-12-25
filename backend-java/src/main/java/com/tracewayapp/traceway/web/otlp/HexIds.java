package com.tracewayapp.traceway.web.otlp;

import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.json.JsonSyntax;
import com.tracewayapp.traceway.json.RawJson;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import tools.jackson.core.JacksonException;

/**
 * Rewrites the hex trace and span ids of an OTLP/JSON document to the base64 that ordinary protobuf JSON has for bytes. It
 * works on bytes: what is not valid Unicode in a value has to reach the next reader, which refuses it.
 */
final class HexIds {
    private static final Set<String> IDS = Set.of("trace_id", "span_id", "parent_span_id");
    /** The lists on the way to a span, a link and a log record. */
    private static final Set<String> LISTS =
            Set.of("resource_spans", "scope_spans", "spans", "links", "resource_logs", "scope_logs", "log_records");
    private static final byte[] NULL = {'n', 'u', 'l', 'l'};

    private HexIds() {}

    static byte[] toBase64(byte[] document, Descriptor type) throws IOException {
        Optional<String> error = JsonSyntax.documentError(document);
        if (error.isPresent()) {
            throw new IOException(error.get());
        }
        try {
            return message(document, type);
        } catch (JacksonException e) {
            throw new IOException(e.getOriginalMessage(), e);
        }
    }

    private static byte[] message(byte[] sent, Descriptor type) throws IOException {
        if (!holds(sent, '{', "map[string]jsontext.Value")) {
            return NULL;
        }
        Map<String, byte[]> members = new TreeMap<>();
        JsonSyntax.members(sent).forEach(member -> members.put(member.name(), member.value()));
        for (Map.Entry<String, byte[]> member : members.entrySet()) {
            FieldDescriptor field = fieldNamed(type, member.getKey());
            if (field != null && IDS.contains(field.getName())) {
                member.setValue(id(member.getKey(), member.getValue()));
            } else if (field != null && LISTS.contains(field.getName())) {
                member.setValue(list(member.getValue(), field.getMessageType()));
            } else {
                member.setValue(compact(member.getValue()));
            }
        }
        List<byte[]> written = new ArrayList<>(members.size());
        for (Map.Entry<String, byte[]> member : members.entrySet()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.writeBytes(Json.encode(member.getKey()));
            out.write(':');
            out.writeBytes(member.getValue());
            written.add(out.toByteArray());
        }
        return joined('{', written, '}');
    }

    private static byte[] list(byte[] sent, Descriptor type) throws IOException {
        if (!holds(sent, '[', "[]jsontext.Value")) {
            return NULL;
        }
        List<byte[]> written = new ArrayList<>();
        for (byte[] item : JsonSyntax.elements(sent)) {
            written.add(message(item, type));
        }
        return joined('[', written, ']');
    }

    private static byte[] joined(char open, List<byte[]> items, char close) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(open);
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) {
                out.write(',');
            }
            out.writeBytes(items.get(i));
        }
        out.write(close);
        return out.toByteArray();
    }

    private static byte[] compact(byte[] value) {
        return RawJson.compact(new String(value, StandardCharsets.ISO_8859_1)).getBytes(StandardCharsets.ISO_8859_1);
    }

    private static FieldDescriptor fieldNamed(Descriptor type, String name) {
        for (FieldDescriptor field : type.getFields()) {
            if (field.getJsonName().equals(name)) {
                return field;
            }
        }
        return type.findFieldByName(name);
    }

    private static byte[] id(String name, byte[] value) throws IOException {
        String text = holds(value, '"', "string") ? Json.decode(JsonSyntax.replaceUnreadable(value), String.class) : "";
        try {
            return Json.encode(Base64.getEncoder().encodeToString(HexFormat.of().parseHex(text)));
        } catch (IllegalArgumentException e) {
            throw new IOException("invalid hexadecimal " + name);
        }
    }

    /** False for a JSON null; anything else that does not start with {@code first} is refused. */
    private static boolean holds(byte[] value, char first, String goType) throws IOException {
        int start = 0;
        while (value[start] <= ' ') {
            start++;
        }
        String kind = switch (value[start]) {
            case 'n' -> null;
            case '{' -> "object";
            case '[' -> "array";
            case '"' -> "string";
            case 't', 'f' -> "bool";
            default -> "number";
        };
        if (kind != null && value[start] != first) {
            throw new IOException("json: cannot unmarshal " + kind + " into Go value of type " + goType);
        }
        return kind != null;
    }
}
