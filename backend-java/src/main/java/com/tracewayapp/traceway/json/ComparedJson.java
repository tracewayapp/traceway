package com.tracewayapp.traceway.json;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.SerializableString;
import com.fasterxml.jackson.core.io.CharacterEscapes;
import com.fasterxml.jackson.core.io.SerializedString;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.tracewayapp.traceway.util.GoFloat;
import java.io.IOException;

/**
 * JSON whose text is compared: an attribute that is a list, which saved filters and rules match as text, or the tags of a metric,
 * which the embedded stores group by. One value has one text, and it is the one the Go server writes into the same databases:
 * {@code <}, {@code >} and {@code &} are escaped, and a number has an exponent only below 1e-6 and from 1e21.
 */
public final class ComparedJson {
    private static final ObjectMapper MAPPER = Json.MAPPER.copy();

    static {
        MAPPER.getFactory().setCharacterEscapes(new Escapes());
        MAPPER.registerModule(new SimpleModule("compared")
                .addSerializer(Double.class, new DoubleSerializer()).addSerializer(double.class, new DoubleSerializer()));
    }

    private ComparedJson() {}

    /** Throws {@link IllegalArgumentException} for NaN and infinity. */
    public static String text(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(e.getOriginalMessage(), e);
        }
    }

    private static final class DoubleSerializer extends JsonSerializer<Double> {
        @Override
        public void serialize(Double value, JsonGenerator out, SerializerProvider serializers) throws IOException {
            if (!Double.isFinite(value)) {
                Json.writeNumber(out, value);
                return;
            }
            double size = Math.abs(value);
            out.writeNumber(size == 0 || size >= 1e-6 && size < 1e21 ? GoFloat.f(value) : GoFloat.e(value).replace("e-0", "e-"));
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
