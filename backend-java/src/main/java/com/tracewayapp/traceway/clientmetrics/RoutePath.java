package com.tracewayapp.traceway.clientmetrics;

import com.tracewayapp.traceway.util.GoStrings;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Turns a raw path into something close to its route template, so /orders/8841 and /orders/8842 are one series. The browser
 * SDK applies the same rules on the device (js-client {@code core/src/metrics/route.ts}), so the two must stay in step.
 */
public final class RoutePath {
    private static final int MAX_SEGMENTS = 6;
    private static final Pattern NUMBER = Pattern.compile("[0-9]+");
    private static final Pattern UUID =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final Pattern HEX = Pattern.compile("[0-9a-fA-F]{8,}");
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_\\-=.~]{20,}");
    private static final Pattern DIGIT = Pattern.compile("[0-9]");
    /**
     * A percent-encoded ASCII character is a value somebody typed or passed through encodeURIComponent, never a route
     * literal. Encoded UTF-8 bytes (%C3%A9) stay, since localized paths have them.
     */
    private static final Pattern ENCODED_ASCII = Pattern.compile("%[0-7][0-9a-fA-F]");

    private RoutePath() {}

    public static String normalize(String raw) {
        int query = queryStart(raw);
        String path = query >= 0 ? raw.substring(0, query) : raw;
        List<String> segments = new ArrayList<>();
        for (String segment : path.split("/")) {
            if (!segment.isEmpty()) {
                segments.add(segments.size() < MAX_SEGMENTS && isId(segment) ? ":id" : segment);
            }
        }
        boolean truncated = segments.size() > MAX_SEGMENTS;
        if (truncated) {
            segments = segments.subList(0, MAX_SEGMENTS);
        }
        String out = "/" + String.join("/", segments);
        while (segments.size() > 1 && GoStrings.utf8Length(out) + (truncated ? 2 : 0) > Guard.MAX_DIMENSION_LENGTH) {
            segments = segments.subList(0, segments.size() - 1);
            truncated = true;
            out = "/" + String.join("/", segments);
        }
        return GoStrings.truncateUtf8(truncated ? out + "/*" : out, Guard.MAX_DIMENSION_LENGTH);
    }

    private static boolean isId(String segment) {
        if (NUMBER.matcher(segment).matches() || UUID.matcher(segment).matches() || ENCODED_ASCII.matcher(segment).find()) {
            return true;
        }
        return DIGIT.matcher(segment).find() && (HEX.matcher(segment).matches() || TOKEN.matcher(segment).matches());
    }

    /**
     * Where the query string or fragment begins, or -1. The value is a route template when the app or its router named the
     * view, and there a "?" ends an optional parameter (/:lang?/about): it is told from a query's by the parameter it ends
     * and the segment after it.
     */
    private static int queryStart(String path) {
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c == '#') {
                return i;
            }
            if (c == '?') {
                int segment = path.lastIndexOf('/', i - 1) + 1;
                boolean optionalParameter = path.charAt(segment) == ':' && i + 1 < path.length() && path.charAt(i + 1) == '/';
                if (!optionalParameter) {
                    return i;
                }
            }
        }
        return -1;
    }
}
