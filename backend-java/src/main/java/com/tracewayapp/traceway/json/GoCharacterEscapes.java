package com.tracewayapp.traceway.json;

import com.fasterxml.jackson.core.SerializableString;
import com.fasterxml.jackson.core.io.CharacterEscapes;
import com.fasterxml.jackson.core.io.SerializedString;

/**
 * encoding/json's string escaping: short escapes for backspace, form feed, newline, carriage return and tab,
 * lowercase six-character hex escapes for the other control characters and, when enabled, for the HTML
 * characters, and escapes for U+2028/U+2029.
 */
final class GoCharacterEscapes extends CharacterEscapes {
    private final int[] ascii;
    private final SerializableString[] asciiSequences = new SerializableString[128];
    private static final SerializableString LS = new SerializedString("\\u2028");
    private static final SerializableString PS = new SerializedString("\\u2029");

    GoCharacterEscapes(boolean escapeHtml) {
        ascii = standardAsciiEscapesForJSON();
        for (int c = 0; c < 0x20; c++) {
            String seq = switch (c) {
                case '\b' -> "\\b";
                case '\f' -> "\\f";
                case '\n' -> "\\n";
                case '\r' -> "\\r";
                case '\t' -> "\\t";
                default -> String.format("\\u%04x", c);
            };
            ascii[c] = ESCAPE_CUSTOM;
            asciiSequences[c] = new SerializedString(seq);
        }
        if (escapeHtml) {
            for (char c : new char[] {'<', '>', '&'}) {
                ascii[c] = ESCAPE_CUSTOM;
                asciiSequences[c] = new SerializedString(String.format("\\u%04x", (int) c));
            }
        }
    }

    @Override
    public int[] getEscapeCodesForAscii() {
        return ascii;
    }

    @Override
    public SerializableString getEscapeSequence(int ch) {
        if (ch < 128) {
            return asciiSequences[ch];
        }
        if (ch == 0x2028) {
            return LS;
        }
        if (ch == 0x2029) {
            return PS;
        }
        return null;
    }
}
