package com.tracewayapp.traceway.http;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Go's net/url escaping, query parsing and path cleaning, byte for byte. */
public final class GoUrl {
    private GoUrl() {}

    public static final class EscapeException extends Exception {
        public EscapeException(String s) {
            super("invalid URL escape \"" + s + "\"");
        }
    }

    /** url.PathUnescape: {@code %XX} decoded, {@code +} kept. */
    public static String pathUnescape(String s) throws EscapeException {
        return unescape(s, false);
    }

    /** url.QueryUnescape: {@code %XX} decoded, {@code +} becomes a space. */
    public static String queryUnescape(String s) throws EscapeException {
        return unescape(s, true);
    }

    private static String unescape(String s, boolean plusIsSpace) throws EscapeException {
        if (s.indexOf('%') < 0 && !(plusIsSpace && s.indexOf('+') >= 0)) {
            return s;
        }
        byte[] in = s.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream(in.length);
        for (int i = 0; i < in.length; i++) {
            byte b = in[i];
            if (b == '%') {
                if (i + 2 >= in.length || hex(in[i + 1]) < 0 || hex(in[i + 2]) < 0) {
                    String bad = new String(in, i, Math.min(3, in.length - i), StandardCharsets.UTF_8);
                    throw new EscapeException(bad);
                }
                out.write(hex(in[i + 1]) << 4 | hex(in[i + 2]));
                i += 2;
            } else if (b == '+' && plusIsSpace) {
                out.write(' ');
            } else {
                out.write(b);
            }
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static int hex(byte c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    }

    /** url.ParseQuery, keeping the first error but every pair it could parse. */
    public static Map<String, List<String>> parseQuery(String query) {
        Map<String, List<String>> m = new LinkedHashMap<>();
        if (query == null || query.isEmpty()) {
            return m;
        }
        for (String part : query.split("&", -1)) {
            if (part.isEmpty() || part.indexOf(';') >= 0) {
                continue;
            }
            int eq = part.indexOf('=');
            String key = eq < 0 ? part : part.substring(0, eq);
            String value = eq < 0 ? "" : part.substring(eq + 1);
            try {
                key = queryUnescape(key);
                value = queryUnescape(value);
            } catch (EscapeException e) {
                continue;
            }
            m.computeIfAbsent(key, k -> new ArrayList<>()).add(value);
        }
        return m;
    }

    /** Whether url.ParseQuery reads every pair without an error. */
    public static boolean isValidQuery(String query) {
        try {
            if (query != null) {
                queryUnescape(query);
            }
            return query == null || query.indexOf(';') < 0;
        } catch (EscapeException e) {
            return false;
        }
    }

    private static boolean shouldEscapePath(char c) {
        if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) {
            return false;
        }
        return switch (c) {
            case '-', '_', '.', '~', '$', '&', '+', ',', '/', ':', ';', '=', '@' -> false;
            default -> true;
        };
    }

    private static boolean shouldEscapeQueryComponent(char c) {
        if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) {
            return false;
        }
        return switch (c) {
            case '-', '_', '.', '~' -> false;
            default -> true;
        };
    }

    /** url.URL.EscapedPath for a path with no valid RawPath. */
    public static String escapePath(String path) {
        return escape(path, false);
    }

    /** url.QueryEscape. */
    public static String queryEscape(String s) {
        return escape(s, true);
    }

    private static String escape(String s, boolean query) {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        StringBuilder b = new StringBuilder(bytes.length);
        for (byte raw : bytes) {
            char c = (char) (raw & 0xff);
            if (query && c == ' ') {
                b.append('+');
            } else if (c >= 0x80 || (query ? shouldEscapeQueryComponent(c) : shouldEscapePath(c))) {
                b.append('%').append("0123456789ABCDEF".charAt(c >> 4)).append("0123456789ABCDEF".charAt(c & 15));
            } else {
                b.append(c);
            }
        }
        return b.toString();
    }

    /** url.Values.Encode: keys sorted, each value query-escaped. */
    public static String encodeQuery(Map<String, List<String>> values) {
        StringBuilder b = new StringBuilder();
        values.keySet().stream().sorted().forEach(k -> {
            for (String v : values.get(k)) {
                if (!b.isEmpty()) {
                    b.append('&');
                }
                b.append(queryEscape(k)).append('=').append(queryEscape(v));
            }
        });
        return b.toString();
    }

    /** path.Clean. */
    public static String cleanPath(String p) {
        if (p.isEmpty()) {
            return ".";
        }
        boolean rooted = p.charAt(0) == '/';
        int n = p.length();
        StringBuilder out = new StringBuilder(n);
        int r = 0;
        int dotdot = 0;
        if (rooted) {
            out.append('/');
            r = 1;
            dotdot = 1;
        }
        while (r < n) {
            char c = p.charAt(r);
            if (c == '/') {
                r++;
            } else if (c == '.' && (r + 1 == n || p.charAt(r + 1) == '/')) {
                r++;
            } else if (c == '.' && p.charAt(r + 1) == '.' && (r + 2 == n || p.charAt(r + 2) == '/')) {
                r += 2;
                if (out.length() > dotdot) {
                    int w = out.length() - 1;
                    while (w > dotdot && out.charAt(w) != '/') {
                        w--;
                    }
                    out.setLength(w);
                } else if (!rooted) {
                    if (!out.isEmpty()) {
                        out.append('/');
                    }
                    out.append("..");
                    dotdot = out.length();
                }
            } else {
                if ((rooted && out.length() != 1) || (!rooted && !out.isEmpty())) {
                    out.append('/');
                }
                while (r < n && p.charAt(r) != '/') {
                    out.append(p.charAt(r));
                    r++;
                }
            }
        }
        if (out.isEmpty()) {
            return ".";
        }
        return out.toString();
    }

    /** html.EscapeString as http.Redirect uses it. */
    public static String htmlEscape(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '<' -> b.append("&lt;");
                case '>' -> b.append("&gt;");
                case '&' -> b.append("&amp;");
                case '\'' -> b.append("&#39;");
                case '"' -> b.append("&#34;");
                default -> b.append(c);
            }
        }
        return b.toString();
    }
}
