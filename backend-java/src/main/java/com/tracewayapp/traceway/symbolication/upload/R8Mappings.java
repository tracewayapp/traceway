package com.tracewayapp.traceway.symbolication.upload;

import java.nio.charset.StandardCharsets;

/** Recognizes the text of an R8 or ProGuard {@code mapping.txt} without building the mapping. */
public final class R8Mappings {
    private static final int SNIFF_BYTES = 1 << 16;
    private static final int SNIFF_LINES = 401;
    private static final String ARROW = " -> ";

    private R8Mappings() {}

    /** {@code android.LooksLikeR8Mapping}: the R8 header or a class line near the start of the file. */
    public static boolean looksLikeOne(byte[] data) {
        String head = new String(data, 0, Math.min(data.length, SNIFF_BYTES), StandardCharsets.ISO_8859_1);
        String[] lines = head.split("\n", SNIFF_LINES + 1);
        for (int i = 0; i < Math.min(lines.length, SNIFF_LINES); i++) {
            if (lines[i].startsWith("# compiler: R8") || isClassLine(lines[i])) {
                return true;
            }
        }
        return false;
    }

    /** Whether a mapping parsed from the file would name at least one class ({@code !ParseMapping(text).IsEmpty()}). */
    public static boolean namesAClass(byte[] data) {
        String text = new String(data, StandardCharsets.ISO_8859_1);
        for (int start = 0; start < text.length(); ) {
            int end = text.indexOf('\n', start);
            end = end < 0 ? text.length() : end;
            if (end > start && !isSpace(text.charAt(start)) && !text.substring(start, end).stripLeading().startsWith("#")
                    && isClassLine(text.substring(start, end))) {
                return true;
            }
            start = end + 1;
        }
        return false;
    }

    /** {@code original.Name -> obfuscated:} */
    private static boolean isClassLine(String line) {
        int arrow = line.indexOf(ARROW);
        if (arrow <= 0 || !line.endsWith(":")) {
            return false;
        }
        int from = arrow + ARROW.length();
        return from < line.length() - 1 && noSpace(line, 0, arrow) && noSpace(line, from, line.length() - 1);
    }

    private static boolean noSpace(String line, int from, int to) {
        for (int i = from; i < to; i++) {
            if (isSpace(line.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isSpace(char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\f' || c == '\r';
    }
}
