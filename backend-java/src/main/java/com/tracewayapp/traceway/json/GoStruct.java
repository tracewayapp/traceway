package com.tracewayapp.traceway.json;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code json.Unmarshal} into a flat struct, for the places where Go shows the decoder's error to the user: the text
 * names the field as the document spells it, and the first mismatch in document order wins.
 */
public final class GoStruct {
    /** The Go type of a field. */
    public enum Kind {
        STRING("string"), INT("int"), BOOL("bool"), STRINGS("[]string"), STRING_MAP("map[string]string");

        private final String go;

        Kind(String go) {
            this.go = go;
        }
    }

    /** What {@code json.Unmarshal} answered instead of a value. */
    public static final class DecodeException extends Exception {
        DecodeException(String message) {
            super(message);
        }
    }

    private final String name;
    private final String qualified;
    private final Map<String, Kind> fields = new LinkedHashMap<>();

    /** @param name the struct as Go names it, {@code SlackAdapter}; {@code pkg} its package */
    public GoStruct(String pkg, String name) {
        this.name = name;
        this.qualified = pkg + "." + name;
    }

    public GoStruct field(String json, Kind kind) {
        fields.put(json, kind);
        return this;
    }

    /** The decoded fields; one the document leaves out (or sets to null) has Go's zero value. */
    public final class Values {
        private final Map<String, Object> values = new LinkedHashMap<>();

        public String text(String field) {
            return (String) values.getOrDefault(field, "");
        }

        public int number(String field) {
            return (int) Math.clamp((Long) values.getOrDefault(field, 0L), Integer.MIN_VALUE, Integer.MAX_VALUE);
        }

        public boolean flag(String field) {
            return (Boolean) values.getOrDefault(field, false);
        }

        @SuppressWarnings("unchecked")
        public List<String> texts(String field) {
            return (List<String>) values.getOrDefault(field, List.of());
        }

        @SuppressWarnings("unchecked")
        public Map<String, String> map(String field) {
            return (Map<String, String>) values.getOrDefault(field, Map.of());
        }
    }

    public Values decode(RawJson raw) throws DecodeException {
        Values out = new Values();
        if (raw == null || raw.text().isBlank()) {
            throw new DecodeException("unexpected end of JSON input");
        }
        try (JsonParser p = GoJson.MAPPER.getFactory().createParser(raw.text())) {
            JsonToken t = p.nextToken();
            if (t == JsonToken.VALUE_NULL) {
                return out;
            }
            if (t != JsonToken.START_OBJECT) {
                throw new DecodeException("json: cannot unmarshal " + kind(p, false) + " into Go value of type " + qualified);
            }
            while (p.nextToken() == JsonToken.FIELD_NAME) {
                String key = p.currentName();
                p.nextToken();
                String field = match(key);
                if (field == null) {
                    p.skipChildren();
                    continue;
                }
                Kind kind = fields.get(field);
                if (p.currentToken() == JsonToken.VALUE_NULL) {
                    if (kind == Kind.STRINGS || kind == Kind.STRING_MAP) {
                        out.values.remove(field);
                    }
                    continue;
                }
                out.values.put(field, value(p, kind, name + "." + key, true, out.values.get(field)));
            }
            return out;
        } catch (IOException e) {
            throw new DecodeException("unexpected end of JSON input");
        }
    }

    private String match(String key) {
        if (fields.containsKey(key)) {
            return key;
        }
        for (String f : fields.keySet()) {
            if (f.equalsIgnoreCase(key)) {
                return f;
            }
        }
        return null;
    }

    private static Object value(JsonParser p, Kind kind, String path, boolean field, Object old)
            throws IOException, DecodeException {
        JsonToken t = p.currentToken();
        switch (kind) {
            case STRING -> {
                if (t == JsonToken.VALUE_STRING) {
                    return p.getText();
                }
            }
            case BOOL -> {
                if (t.isBoolean()) {
                    return t == JsonToken.VALUE_TRUE;
                }
            }
            case INT -> {
                if (t.isNumeric()) {
                    try {
                        return Long.parseLong(p.getText());
                    } catch (NumberFormatException e) {
                        throw mismatch(p, kind, path, field);
                    }
                }
            }
            case STRINGS -> {
                if (t == JsonToken.START_ARRAY) {
                    List<String> list = new ArrayList<>();
                    while (p.nextToken() != JsonToken.END_ARRAY) {
                        list.add(p.currentToken() == JsonToken.VALUE_NULL ? ""
                                : (String) value(p, Kind.STRING, path + "." + list.size(), false, null));
                    }
                    return list;
                }
            }
            case STRING_MAP -> {
                if (t == JsonToken.START_OBJECT) {
                    Map<String, String> map = new LinkedHashMap<>();
                    if (old instanceof Map<?, ?> before) {
                        before.forEach((k, v) -> map.put((String) k, (String) v));
                    }
                    while (p.nextToken() == JsonToken.FIELD_NAME) {
                        String key = p.currentName();
                        p.nextToken();
                        map.put(key, p.currentToken() == JsonToken.VALUE_NULL ? ""
                                : (String) value(p, Kind.STRING, path + "." + key, true, null));
                    }
                    return map;
                }
            }
        }
        throw mismatch(p, kind, path, field);
    }

    private static DecodeException mismatch(JsonParser p, Kind kind, String path, boolean field) throws IOException {
        return new DecodeException("json: cannot unmarshal " + kind(p, kind == Kind.INT) + " into "
                + (field ? "Go struct field " : "") + path + " of type " + kind.go);
    }

    private static String kind(JsonParser p, boolean literal) throws IOException {
        return switch (p.currentToken()) {
            case VALUE_NUMBER_INT, VALUE_NUMBER_FLOAT -> literal ? "number " + p.getText() : "number";
            case VALUE_TRUE, VALUE_FALSE -> "bool";
            case VALUE_STRING -> "string";
            case START_ARRAY -> "array";
            default -> "object";
        };
    }
}
