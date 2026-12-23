package com.tracewayapp.traceway.ingest.otlp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.JsonSyntax;
import com.tracewayapp.traceway.json.RawJson;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/** Rewrites the hex trace and span ids of an OTLP/JSON document to the base64 that ordinary protobuf JSON has for bytes. */
final class HexIds {
    private static final Set<String> IDS = Set.of("trace_id", "span_id", "parent_span_id");
    /** The lists on the way to a span, a link and a log record. */
    private static final Set<String> LISTS =
            Set.of("resource_spans", "scope_spans", "spans", "links", "resource_logs", "scope_logs", "log_records");

    private final Charset charset;

    /** @param charset how the document's bytes stand in its text */
    private HexIds(Charset charset) {
        this.charset = charset;
    }

    static byte[] toBase64(byte[] document, Descriptor type) throws IOException {
        Optional<String> error = JsonSyntax.documentError(document);
        if (error.isPresent()) {
            throw new IOException(error.get());
        }
        // The next reader refuses text that is not UTF-8, so its bytes have to come through unchanged.
        Charset charset = JsonSyntax.isUtf8(document) ? StandardCharsets.UTF_8 : StandardCharsets.ISO_8859_1;
        try {
            return new HexIds(charset).rewrite(new RawJson(new String(document, charset).strip()), type).text().getBytes(charset);
        } catch (JsonProcessingException e) {
            byte[] readable = JsonSyntax.replaceUnreadable(document);
            if (readable == document) {
                throw e;
            }
            return toBase64(readable, type);
        }
    }

    private RawJson rewrite(RawJson message, Descriptor type) throws IOException {
        Map<String, RawJson> members = read(message, '{', "map[string]jsontext.Value", new TypeReference<TreeMap<String, RawJson>>() {});
        if (members == null) {
            return message;
        }
        if (charset == StandardCharsets.ISO_8859_1) {
            members = withReadableNames(members);
        }
        for (Map.Entry<String, RawJson> member : members.entrySet()) {
            FieldDescriptor field = fieldNamed(type, member.getKey());
            if (field == null) {
                continue;
            }
            if (IDS.contains(field.getName())) {
                member.setValue(id(member.getKey(), member.getValue()));
            } else if (LISTS.contains(field.getName())) {
                List<RawJson> items = read(member.getValue(), '[', "[]jsontext.Value", new TypeReference<List<RawJson>>() {});
                if (items != null) {
                    List<RawJson> rewritten = new ArrayList<>(items.size());
                    for (RawJson item : items) {
                        rewritten.add(rewrite(item, field.getMessageType()));
                    }
                    member.setValue(RawJson.of(rewritten));
                }
            }
        }
        return RawJson.of(members);
    }

    /** Go reads the names at this level, and so replaces what is not UTF-8 in them; the values stay as they were sent. */
    private static Map<String, RawJson> withReadableNames(Map<String, RawJson> members) {
        Map<String, RawJson> readable = new TreeMap<>();
        members.forEach((name, value) -> readable.put(new String(
                JsonSyntax.replaceUnreadable(name.getBytes(StandardCharsets.ISO_8859_1)), StandardCharsets.ISO_8859_1), value));
        return readable;
    }

    private static FieldDescriptor fieldNamed(Descriptor type, String name) {
        for (FieldDescriptor field : type.getFields()) {
            if (field.getJsonName().equals(name)) {
                return field;
            }
        }
        return type.findFieldByName(name);
    }

    private static RawJson id(String name, RawJson value) throws IOException {
        String text = read(value, '"', "string", new TypeReference<String>() {});
        try {
            return RawJson.of(Base64.getEncoder().encodeToString(HexFormat.of().parseHex(text == null ? "" : text)));
        } catch (IllegalArgumentException e) {
            throw new IOException("invalid hexadecimal " + name);
        }
    }

    /** Null for a JSON null. */
    private static <T> T read(RawJson value, char start, String goType, TypeReference<T> type) throws IOException {
        if (value.text().equals("null")) {
            return null;
        }
        if (value.text().charAt(0) != start) {
            throw new IOException("json: cannot unmarshal " + kind(value.text().charAt(0)) + " into Go value of type " + goType);
        }
        return GoJson.decode(value.bytes(), type);
    }

    private static String kind(char first) {
        return switch (first) {
            case '{' -> "object";
            case '[' -> "array";
            case '"' -> "string";
            case 't', 'f' -> "bool";
            default -> "number";
        };
    }
}
