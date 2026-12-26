package com.tracewayapp.traceway.json;

import com.tracewayapp.traceway.util.FloatText;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.SerializableString;
import tools.jackson.core.io.CharacterEscapes;
import tools.jackson.core.io.SerializedString;
import tools.jackson.databind.ObjectWriter;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.module.SimpleModule;

/**
 * JSON whose text is compared: an attribute that is a list, which saved filters and rules match as text, or the tags of a metric,
 * which the embedded stores group by. One value has one text, and it is the one the Go server writes into the same databases:
 * {@code <}, {@code >} and {@code &} are escaped, and a number has an exponent only below 1e-6 and from 1e21.
 */
public final class ComparedJson {
    private static final ObjectWriter WRITER = Json.MAPPER.rebuild()
            .addModule(new SimpleModule("compared")
                    .addSerializer(Double.class, new DoubleSerializer()).addSerializer(double.class, new DoubleSerializer()))
            .build().writer().with(new Escapes());

    private ComparedJson() {}

    /** Throws {@link IllegalArgumentException} for NaN and infinity. */
    public static String text(Object value) {
        try {
            return WRITER.writeValueAsString(value);
        } catch (JacksonException e) {
            throw new IllegalArgumentException(e.getOriginalMessage(), e);
        }
    }

    /** The same text for a map of strings, without the setup a mapper needs for each value: every stored row has such maps. */
    public static String text(Map<String, String> fields) {
        String[] names = fields.keySet().toArray(String[]::new);
        Arrays.sort(names);
        StringBuilder out = new StringBuilder(48 * names.length + 2);
        char separator = '{';
        for (String name : names) {
            quote(out.append(separator), name);
            String value = fields.get(name);
            out.append(':');
            if (value == null) {
                out.append("null");
            } else {
                quote(out, value);
            }
            separator = ',';
        }
        return separator == '{' ? "{}" : out.append('}').toString();
    }

    private static void quote(StringBuilder out, String text) {
        out.append('"');
        int start = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= ' ' && c != '"' && c != '\\' && c != '<' && c != '>' && c != '&' && c != 0x2028 && c != 0x2029) {
                continue;
            }
            out.append(text, start, i);
            start = i + 1;
            switch (c) {
                case '"', '\\' -> out.append('\\').append(c);
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                default -> out.append("\\u").append(HexFormat.of().toHexDigits(c));
            }
        }
        out.append(text, start, text.length()).append('"');
    }

    private static final class DoubleSerializer extends ValueSerializer<Double> {
        @Override
        public void serialize(Double value, JsonGenerator out, SerializationContext serializers) {
            if (!Double.isFinite(value)) {
                Json.writeNumber(out, value);
                return;
            }
            double size = Math.abs(value);
            out.writeNumber(size == 0 || size >= 1e-6 && size < 1e21 ? FloatText.f(value) : FloatText.e(value).replace("e-0", "e-"));
        }
    }

    private static final class Escapes extends CharacterEscapes {
        private final int[] ascii = standardAsciiEscapesForJSON();

        Escapes() {
            for (char c = 0; c < ' '; c++) {
                // The others, such as \n, have an escape of one letter.
                if (ascii[c] < 0) {
                    ascii[c] = ESCAPE_CUSTOM;
                }
            }
            ascii['<'] = ESCAPE_CUSTOM;
            ascii['>'] = ESCAPE_CUSTOM;
            ascii['&'] = ESCAPE_CUSTOM;
        }

        @Override
        public int[] getEscapeCodesForAscii() {
            return ascii;
        }

        @Override
        public SerializableString getEscapeSequence(int c) {
            return c < 128 || c == 0x2028 || c == 0x2029 ? new SerializedString("\\u%04x".formatted(c)) : null;
        }
    }
}
