package com.tracewayapp.traceway.monitoring;

import com.tracewayapp.traceway.net.Url;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * {@code MONITORING_TRACEWAY_URL}: {@code <project token>@<instance URL>}, with the rules every Traceway SDK uses.
 *
 * @param base the instance URL without an {@code /api}, {@code /api/report} or {@code /api/otel} suffix
 */
public record ConnectionString(String token, String base) {
    private static final Pattern SCHEME = Pattern.compile("^[A-Za-z][A-Za-z0-9+.-]*://");
    private static final Set<String> PLAIN_HTTP_HOSTS = Set.of("localhost", "127.0.0.1", "10.0.2.2", "[::1]");

    public static ConnectionString parse(String text) {
        String s = text.strip();
        int at = s.indexOf('@');
        if (at < 0 || s.substring(0, at).isBlank()) {
            throw new IllegalArgumentException("self-monitoring connection string must look like <project token>@<instance URL>");
        }
        String url = s.substring(at + 1);
        try {
            return new ConnectionString(s.substring(0, at).strip(), normalize(url, true));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("self-monitoring connection string has an invalid instance URL \"" + url + "\"");
        }
    }

    /**
     * {@code traceway.NormalizeBaseURL}: any spelling of a server URL (no scheme, a trailing slash, an {@code /api} or
     * {@code /api/report} suffix, a query string) as its base URL. Another path is kept: a server under a sub-path.
     */
    public static String normalizeBaseUrl(String raw) {
        return normalize(raw, false);
    }

    private static String normalize(String raw, boolean dropOtelSuffix) {
        String s = raw.strip();
        if (s.isEmpty()) {
            throw new IllegalArgumentException("the instance URL is empty");
        }
        if (!SCHEME.matcher(s).find()) {
            s = (PLAIN_HTTP_HOSTS.contains(hostWithoutPort(s).toLowerCase(Locale.ROOT)) ? "http://" : "https://") + s;
        }
        s = s.substring(0, firstOf(s, "?#"));
        requireHttpUrl(s);
        // The authority can itself be named "api", so only the path loses its suffix.
        int authorityStart = s.indexOf("://") + 3;
        int slash = s.indexOf('/', authorityStart);
        String authority = slash < 0 ? s : s.substring(0, slash);
        String path = trimSlashes(slash < 0 ? "" : s.substring(slash));
        if (path.endsWith("/api/report")) {
            path = path.substring(0, path.length() - "/api/report".length());
        } else if (dropOtelSuffix && path.endsWith("/api/otel")) {
            path = path.substring(0, path.length() - "/api/otel".length());
        } else if (path.endsWith("/api")) {
            path = path.substring(0, path.length() - "/api".length());
        }
        return authority + trimSlashes(path);
    }

    private static void requireHttpUrl(String s) {
        Url url;
        try {
            url = Url.parse(s);
        } catch (Url.ParseException e) {
            url = null;
        }
        if (url == null || !(url.scheme().equals("http") || url.scheme().equals("https")) || url.hostname().isEmpty()) {
            throw new IllegalArgumentException("the instance URL must be an http(s) URL with a host");
        }
    }

    private static String trimSlashes(String path) {
        int end = path.length();
        while (end > 0 && path.charAt(end - 1) == '/') {
            end--;
        }
        return path.substring(0, end);
    }

    private static String hostWithoutPort(String text) {
        String s = text.substring(0, firstOf(text, "/?#"));
        if (s.startsWith("[")) {
            int end = s.indexOf(']');
            return end < 0 ? s : s.substring(0, end + 1);
        }
        int colon = s.lastIndexOf(':');
        return colon < 0 ? s : s.substring(0, colon);
    }

    private static int firstOf(String s, String chars) {
        for (int i = 0; i < s.length(); i++) {
            if (chars.indexOf(s.charAt(i)) >= 0) {
                return i;
            }
        }
        return s.length();
    }
}
