package com.tracewayapp.traceway.util;

import com.tracewayapp.traceway.util.UrlText;
import java.io.ByteArrayOutputStream;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Go's {@code url.Parse}. java.net.URI rejects addresses Go accepts and accepts some Go rejects, and redirect URIs and
 * RFC 8707 resources are compared by what Go makes of them.
 *
 * @param scheme   lower case, {@code ""} for a relative reference
 * @param host     host and port, unescaped
 * @param path     unescaped
 * @param rawQuery as written, without the {@code ?}
 * @param fragment unescaped
 */
public record UriReference(String scheme, String opaque, String host, String path, String rawQuery, String fragment) {
    private static final Pattern USERINFO = Pattern.compile("[A-Za-z0-9\\-._:~!$&'()*+,;=%@]*");
    private static final Pattern IPV6 = Pattern.compile("[0-9A-Fa-f:.]*:[0-9A-Fa-f:.]*");
    private static final String HOST_PUNCTUATION = "!$&'()*+,;=:[]<>\"-_.~";

    /** Null when Go's parser returns an error. */
    public static UriReference parse(String raw) {
        int hash = raw.indexOf('#');
        String url = hash < 0 ? raw : raw.substring(0, hash);
        for (int i = 0; i < url.length(); i++) {
            if (url.charAt(i) < ' ' || url.charAt(i) == 0x7F) {
                return null;
            }
        }
        String fragment = hash < 0 ? "" : pathUnescape(raw.substring(hash + 1));
        if (fragment == null) {
            return null;
        }
        if (url.equals("*")) {
            return new UriReference("", "", "", "*", "", fragment);
        }
        int colon = schemeEnd(url);
        if (colon == 0) {
            return null;
        }
        String scheme = colon < 0 ? "" : url.substring(0, colon).toLowerCase(Locale.ROOT);
        String rest = colon < 0 ? url : url.substring(colon + 1);
        int question = rest.indexOf('?');
        String query = question < 0 ? "" : rest.substring(question + 1);
        rest = question < 0 ? rest : rest.substring(0, question);
        if (!rest.startsWith("/")) {
            if (!scheme.isEmpty()) {
                return new UriReference(scheme, rest, "", "", query, fragment);
            }
            int slash = rest.indexOf('/');
            if ((slash < 0 ? rest : rest.substring(0, slash)).contains(":")) {
                return null;
            }
        }
        String host = "";
        if ((!scheme.isEmpty() || !rest.startsWith("///")) && rest.startsWith("//")) {
            String authority = rest.substring(2);
            int slash = authority.indexOf('/');
            rest = slash < 0 ? "" : authority.substring(slash);
            host = parseAuthority(scheme, slash < 0 ? authority : authority.substring(0, slash));
            if (host == null) {
                return null;
            }
        }
        String path = pathUnescape(rest);
        return path == null ? null : new UriReference(scheme, "", host, path, query, fragment);
    }

    /** {@code u.Hostname()}: no port, no IPv6 brackets. */
    public String hostname() {
        int colon = host.lastIndexOf(':');
        String name = colon >= 0 && validOptionalPort(host.substring(colon)) ? host.substring(0, colon) : host;
        return name.startsWith("[") && name.endsWith("]") ? name.substring(1, name.length() - 1) : name;
    }

    /** {@code u.Port()}: {@code ""} when absent. */
    public String port() {
        int colon = host.lastIndexOf(':');
        return colon >= 0 && validOptionalPort(host.substring(colon)) ? host.substring(colon + 1) : "";
    }

    /** The index of the scheme's colon, 0 for a leading colon, -1 when there is no scheme. */
    private static int schemeEnd(String url) {
        for (int i = 0; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c == ':') {
                return i;
            }
            boolean letter = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
            boolean later = (c >= '0' && c <= '9') || c == '+' || c == '-' || c == '.';
            if (!letter && (!later || i == 0)) {
                return -1;
            }
        }
        return -1;
    }

    private static String parseAuthority(String scheme, String authority) {
        int at = authority.lastIndexOf('@');
        if (at >= 0) {
            String user = authority.substring(0, at);
            if (!USERINFO.matcher(user).matches() || pathUnescape(user) == null) {
                return null;
            }
        }
        return parseHost(scheme, authority.substring(at + 1));
    }

    private static String parseHost(String scheme, String host) {
        int open = host.lastIndexOf('[');
        if (open > 0) {
            return null;
        }
        if (open == 0) {
            int close = host.lastIndexOf(']');
            if (close < 0 || !validOptionalPort(host.substring(close + 1))) {
                return null;
            }
            String inner = host.substring(1, close);
            int zone = inner.indexOf("%25");
            String address = hostUnescape(zone < 0 ? inner : inner.substring(0, zone));
            String zoneName = zone < 0 ? "" : pathUnescape(inner.substring(zone));
            if (address == null || zoneName == null || !isIpv6(address)) {
                return null;
            }
            return "[" + address + zoneName + "]" + host.substring(close + 1);
        }
        int first = host.indexOf(':');
        if (first >= 0) {
            boolean web = scheme.equals("http") || scheme.equals("https");
            if (!validOptionalPort(host.substring(web ? first : host.lastIndexOf(':')))) {
                return null;
            }
        }
        return hostUnescape(host);
    }

    private static boolean isIpv6(String address) {
        if (!IPV6.matcher(address).matches()) {
            return false;
        }
        try {
            InetAddress.getByName("[" + address + "]");
            return true;
        } catch (UnknownHostException e) {
            return false;
        }
    }

    private static boolean validOptionalPort(String port) {
        return port.isEmpty() || (port.charAt(0) == ':' && port.chars().skip(1).allMatch(c -> c >= '0' && c <= '9'));
    }

    private static String pathUnescape(String s) {
        try {
            return UrlText.pathUnescape(s);
        } catch (UrlText.EscapeException e) {
            return null;
        }
    }

    /** In a host only non-ASCII bytes (and the percent sign) may be escaped, and few ASCII characters are allowed. */
    private static String hostUnescape(String s) {
        byte[] in = s.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream(in.length);
        for (int i = 0; i < in.length; i++) {
            char c = (char) (in[i] & 0xff);
            if (c == '%') {
                int hi = i + 2 < in.length ? Character.digit(in[i + 1], 16) : -1;
                int lo = i + 2 < in.length ? Character.digit(in[i + 2], 16) : -1;
                int value = hi << 4 | lo;
                if (hi < 0 || lo < 0 || (hi < 8 && value != '%')) {
                    return null;
                }
                out.write(value);
                i += 2;
                continue;
            }
            boolean alphanumeric = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');
            if (c < 0x80 && !alphanumeric && HOST_PUNCTUATION.indexOf(c) < 0) {
                return null;
            }
            out.write(c);
        }
        return out.toString(StandardCharsets.UTF_8);
    }
}
