package com.tracewayapp.traceway.services.ingest.hash;

import com.tracewayapp.traceway.util.Strings;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * The hash that groups exceptions into issues: a digest of the stack trace without the parts that differ between two
 * occurrences of one error. The result must equal the Go server's for every input, or issues split on migration.
 *
 * <p>Go's regular expressions run in linear time. The steps whose pattern would backtrack quadratically here, on input
 * any browser can send, are written out by hand.
 */
public final class ExceptionHash {
    private static final Pattern CAUSED_BY = Pattern.compile(
            "(?md)^(Caused by:[\\t\\n\\f\\r ]*[\\w.$]+):[\\t\\n\\f\\r ]*.+");
    private static final Pattern ERROR_MESSAGE = Pattern.compile("(?md)^(\\*?[\\w.]+):[\\t\\n\\f\\r ]*.+");
    private static final Pattern VERSION = Pattern.compile("@v[\\d.]+");
    private static final Pattern HEX = Pattern.compile("0x[0-9a-fA-F]+");
    private static final Pattern UUID = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final Pattern LARGE_NUMBER = Pattern.compile("(^|[^:\\d])(\\d{5,})(\\z|[^\\d])");
    private static final Pattern EMAIL = Pattern.compile("(?:\\G|(?<![\\w.\\-]))[\\w.\\-]++@[\\w.\\-]+\\.\\w+");
    private static final Pattern IP = Pattern.compile("\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}(:\\d+)?");
    private static final Pattern GOROUTINE = Pattern.compile("goroutine \\d+");
    private static final Pattern JAVA_LINE = Pattern.compile("\\((\\w[\\w.$]*\\.(?:java|kt|scala)):\\d+\\)");
    private static final Pattern JAVA_ELLIPSIS = Pattern.compile("\\.\\.\\. \\d+ more");
    private static final Pattern SPACES = Pattern.compile("[ \\t]+");
    private static final Pattern NEWLINES = Pattern.compile("\\n+");

    private ExceptionHash() {}

    /** @param isMessage a captured message, which is hashed as written */
    public static String of(String stackTrace, boolean isMessage) {
        if (isMessage) {
            return digest(Strings.trimSpace(stackTrace));
        }
        String issueType = AppIssueFingerprint.issueType(stackTrace);
        return digest(issueType != null
                ? AppIssueFingerprint.of(issueType, stackTrace)
                : Strings.trimSpace(normalize(stackTrace)));
    }

    private static String normalize(String trace) {
        String text = CAUSED_BY.matcher(trace).replaceAll("$1");
        text = ERROR_MESSAGE.matcher(text).replaceAll("$1");
        text = hideJsFunctionNames(text);
        text = removeUrlOrigins(text);
        text = removeDirectories(text);
        text = removeLaterColumns(text);
        text = VERSION.matcher(text).replaceAll("");
        text = hideHex(text);
        text = UUID.matcher(text).replaceAll("<uuid>");
        text = LARGE_NUMBER.matcher(text).replaceAll("$1<id>$3");
        text = EMAIL.matcher(text).replaceAll("<email>");
        text = IP.matcher(text).replaceAll("<ip>");
        text = GOROUTINE.matcher(text).replaceAll("goroutine <n>");
        text = JAVA_LINE.matcher(text).replaceAll("($1)");
        text = JAVA_ELLIPSIS.matcher(text).replaceAll("... more");
        text = SPACES.matcher(text).replaceAll(" ");
        return NEWLINES.matcher(text).replaceAll("\n");
    }

    static String hideHex(String text) {
        return HEX.matcher(text).replaceAll("<hex>");
    }

    /**
     * {@code (?m)^( {0,4})(.+)\(\)(\n {4}.+:\d+:\d+)$}: a function name directly above its location is derived from that
     * location and changes as symbolication improves, so it must not group.
     */
    private static String hideJsFunctionNames(String text) {
        if (!text.contains("()\n")) {
            return text;
        }
        String[] lines = text.split("\n", -1);
        for (int i = 0; i + 1 < lines.length; i++) {
            String line = lines[i];
            int nameEnd = line.length() - 2;
            if (nameEnd < 1 || !line.endsWith("()") || !isJsLocation(lines[i + 1])) {
                continue;
            }
            int indent = 0;
            while (indent < 4 && indent < nameEnd - 1 && line.charAt(indent) == ' ') {
                indent++;
            }
            lines[i] = line.substring(0, indent) + "<fn>";
            i++;
        }
        return String.join("\n", lines);
    }

    private static boolean isJsLocation(String line) {
        if (!line.startsWith("    ")) {
            return false;
        }
        int column = numberStart(line, line.length());
        int row = column < 0 ? -1 : numberStart(line, column - 1);
        return row > 5;
    }

    /** Where the digits that end at {@code end} begin, if a colon stands in front of them; -1 otherwise. */
    private static int numberStart(String line, int end) {
        int start = end;
        while (start > 0 && isDigit(line.charAt(start - 1))) {
            start--;
        }
        return start < end && start > 0 && line.charAt(start - 1) == ':' ? start : -1;
    }

    /** {@code [a-zA-Z][a-zA-Z0-9+.\-]*://[^/\s]*} */
    private static String removeUrlOrigins(String text) {
        int separator = text.indexOf("://");
        if (separator < 0) {
            return text;
        }
        StringBuilder out = new StringBuilder(text.length());
        int copied = 0;
        while (separator >= 0) {
            int start = -1;
            for (int i = separator - 1; i >= copied && isSchemeChar(text.charAt(i)); i--) {
                if (isLetter(text.charAt(i))) {
                    start = i;
                }
            }
            int next = separator + 3;
            if (start >= 0) {
                while (next < text.length() && text.charAt(next) != '/' && !isSpace(text.charAt(next))) {
                    next++;
                }
                out.append(text, copied, start);
                copied = next;
            }
            separator = text.indexOf("://", start >= 0 ? next : separator + 1);
        }
        return out.append(text, copied, text.length()).toString();
    }

    /** {@code /[^\s:]+/([^/\s:]+:\d+)} becomes its file name and line. */
    private static String removeDirectories(String text) {
        StringBuilder out = new StringBuilder(text.length());
        int position = 0;
        while (position < text.length()) {
            int firstSlash = -1;
            int lastSlash = -1;
            int end = position;
            for (; end < text.length() && text.charAt(end) != ':' && !isSpace(text.charAt(end)); end++) {
                if (text.charAt(end) == '/') {
                    firstSlash = firstSlash < 0 ? end : firstSlash;
                    lastSlash = end;
                }
            }
            boolean hasLine = end + 1 < text.length() && text.charAt(end) == ':' && isDigit(text.charAt(end + 1));
            if (hasLine && firstSlash >= 0 && lastSlash >= firstSlash + 2 && lastSlash + 1 < end) {
                int digits = end + 1;
                while (digits < text.length() && isDigit(text.charAt(digits))) {
                    digits++;
                }
                out.append(text, position, firstSlash).append(text, lastSlash + 1, digits);
                position = digits;
            } else {
                int next = Math.min(end + 1, text.length());
                out.append(text, position, next);
                position = next;
            }
        }
        return out.toString();
    }

    /**
     * {@code (?m)^(\s*.+:(?:[2-9]|[1-9]\d+)):\d+$}: the column only tells frames apart on line 1, where minified bundles
     * put everything.
     */
    private static String removeLaterColumns(String text) {
        String[] lines = text.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            int column = numberStart(line, line.length());
            int row = column < 0 ? -1 : numberStart(line, column - 1);
            if (row < 2) {
                continue;
            }
            int digits = column - 1 - row;
            char first = line.charAt(row);
            if (digits == 1 ? first >= '2' : first >= '1') {
                lines[i] = line.substring(0, column - 1);
            }
        }
        return String.join("\n", lines);
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private static boolean isLetter(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    private static boolean isSchemeChar(char c) {
        return isLetter(c) || isDigit(c) || c == '+' || c == '.' || c == '-';
    }

    private static boolean isSpace(char c) {
        return c == ' ' || (c >= '\t' && c <= '\r' && c != 0x0B);
    }

    private static String digest(String text) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
