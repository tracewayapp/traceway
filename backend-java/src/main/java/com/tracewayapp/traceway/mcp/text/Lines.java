package com.tracewayapp.traceway.mcp.text;

import java.util.ArrayList;
import java.util.List;

/** Line helpers that keep every newline where the source has it. */
final class Lines {
    private Lines() {}

    /** Splits after each newline; text ending in one yields a last empty line, as Go's {@code strings.SplitAfter}. */
    static List<String> splitAfter(String text) {
        List<String> lines = new ArrayList<>();
        int start = 0;
        for (int at = text.indexOf('\n'); at >= 0; at = text.indexOf('\n', start)) {
            lines.add(text.substring(start, at + 1));
            start = at + 1;
        }
        lines.add(text.substring(start));
        return lines;
    }

    static String chomp(String line) {
        int end = line.length();
        while (end > 0 && line.charAt(end - 1) == '\n') {
            end--;
        }
        return line.substring(0, end);
    }
}
