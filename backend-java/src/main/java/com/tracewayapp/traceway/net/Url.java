package com.tracewayapp.traceway.net;

import com.tracewayapp.traceway.http.IpAddresses;
import com.tracewayapp.traceway.util.GoQuote;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Go's {@code url.URL}: parsing with the same accepted grammar and error texts, resolution of references, and the
 * same rendering. Immutable.
 */
public final class Url {
    /** {@code *url.Error} of {@code url.Parse}: {@code parse "raw": cause}. */
    public static final class ParseException extends Exception {
        private final String cause;

        ParseException(String cause) {
            super(cause);
            this.cause = cause;
        }

        private ParseException(String raw, String cause) {
            super("parse " + GoQuote.quote(raw) + ": " + cause);
            this.cause = cause;
        }

        /** The text without the {@code parse "raw": } prefix. */
        public String reason() {
            return cause;
        }
    }

    /** {@code url.Userinfo}; a null password means none was given. */
    public record User(String name, String password) {
        @Override
        public String toString() {
            String s = escape(name, Mode.USER);
            return password == null ? s : s + ":" + escape(password, Mode.USER);
        }
    }

    private enum Mode { PATH, HOST, ZONE, USER, FRAGMENT }

    private final String scheme;
    private final String opaque;
    private final User user;
    private final String host;
    private final String path;
    private final String rawPath;
    private final boolean omitHost;
    private final boolean forceQuery;
    private final String rawQuery;
    private final String fragment;
    private final String rawFragment;

    private Url(String scheme, String opaque, User user, String host, String path, String rawPath, boolean omitHost,
                boolean forceQuery, String rawQuery, String fragment, String rawFragment) {
        this.scheme = scheme;
        this.opaque = opaque;
        this.user = user;
        this.host = host;
        this.path = path;
        this.rawPath = rawPath;
        this.omitHost = omitHost;
        this.forceQuery = forceQuery;
        this.rawQuery = rawQuery;
        this.fragment = fragment;
        this.rawFragment = rawFragment;
    }

    public String scheme() {
        return scheme;
    }

    public User user() {
        return user;
    }

    /** {@code u.Host}: host and port as written. */
    public String host() {
        return host;
    }

    public String path() {
        return path;
    }

    public String rawQuery() {
        return rawQuery;
    }

    public String fragment() {
        return fragment;
    }

    // ---- parsing ---------------------------------------------------------------------------------------------

    /** {@code url.Parse}. */
    public static Url parse(String raw) throws ParseException {
        int hash = raw.indexOf('#');
        String u = hash < 0 ? raw : raw.substring(0, hash);
        String frag = hash < 0 ? "" : raw.substring(hash + 1);
        Url url;
        try {
            url = parseWithoutFragment(u);
        } catch (ParseException e) {
            throw new ParseException(u, e.reason());
        }
        if (frag.isEmpty()) {
            return url;
        }
        try {
            String decoded = unescape(frag, Mode.FRAGMENT);
            String rawFrag = escape(decoded, Mode.FRAGMENT).equals(frag) ? "" : frag;
            return new Url(url.scheme, url.opaque, url.user, url.host, url.path, url.rawPath, url.omitHost,
                    url.forceQuery, url.rawQuery, decoded, rawFrag);
        } catch (ParseException e) {
            throw new ParseException(raw, e.reason());
        }
    }

    private static Url parseWithoutFragment(String raw) throws ParseException {
        if (hasControlByte(raw)) {
            throw new ParseException("net/url: invalid control character in URL");
        }
        if (raw.equals("*")) {
            return new Url("", "", null, "", "*", "", false, false, "", "", "");
        }
        int colon = schemeEnd(raw);
        String scheme = colon < 0 ? "" : lowerAscii(raw.substring(0, colon));
        String rest = raw.substring(colon + 1);
        boolean forceQuery = false;
        String query = "";
        int question = rest.indexOf('?');
        if (question >= 0 && question == rest.length() - 1) {
            forceQuery = true;
            rest = rest.substring(0, question);
        } else if (question >= 0) {
            query = rest.substring(question + 1);
            rest = rest.substring(0, question);
        }
        if (!rest.startsWith("/")) {
            if (!scheme.isEmpty()) {
                return new Url(scheme, rest, null, "", "", "", false, forceQuery, query, "", "");
            }
            int slash = rest.indexOf('/');
            if ((slash < 0 ? rest : rest.substring(0, slash)).indexOf(':') >= 0) {
                throw new ParseException("first path segment in URL cannot contain colon");
            }
        }
        User user = null;
        String host = "";
        boolean omitHost = false;
        if ((!scheme.isEmpty() || !rest.startsWith("///")) && rest.startsWith("//")) {
            int slash = rest.indexOf('/', 2);
            String authority = slash < 0 ? rest.substring(2) : rest.substring(2, slash);
            rest = slash < 0 ? "" : rest.substring(slash);
            int at = authority.lastIndexOf('@');
            host = parseHost(scheme, authority.substring(at + 1));
            if (at >= 0) {
                user = parseUser(authority.substring(0, at));
            }
        } else if (!scheme.isEmpty() && rest.startsWith("/")) {
            omitHost = true;
        }
        String path = unescape(rest, Mode.PATH);
        return new Url(scheme, "", user, host, path, rawPathFor(path, rest), omitHost, forceQuery, query, "", "");
    }

    private static String rawPathFor(String path, String escaped) {
        return escape(path, Mode.PATH).equals(escaped) ? "" : escaped;
    }

    static boolean hasControlByte(String s) {
        return s.chars().anyMatch(c -> c < ' ' || c == 0x7f);
    }

    private static int schemeEnd(String raw) throws ParseException {
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (asciiLetter(c)) {
                continue;
            }
            if (asciiDigit(c) || c == '+' || c == '-' || c == '.') {
                if (i == 0) {
                    return -1;
                }
                continue;
            }
            if (c == ':') {
                if (i == 0) {
                    throw new ParseException("missing protocol scheme");
                }
                return i;
            }
            return -1;
        }
        return -1;
    }

    private static User parseUser(String info) throws ParseException {
        boolean valid = info.chars().allMatch(c -> asciiLetter(c) || asciiDigit(c) || "-._:~!$&'()*+,;=%@".indexOf(c) >= 0);
        if (!valid) {
            throw new ParseException("net/url: invalid userinfo");
        }
        int colon = info.indexOf(':');
        if (colon < 0) {
            return new User(unescape(info, Mode.USER), null);
        }
        return new User(unescape(info.substring(0, colon), Mode.USER), unescape(info.substring(colon + 1), Mode.USER));
    }

    private static String parseHost(String scheme, String host) throws ParseException {
        int open = host.lastIndexOf('[');
        if (open > 0) {
            throw new ParseException("invalid IP-literal");
        }
        if (open == 0) {
            return parseIpLiteral(host);
        }
        int first = host.indexOf(':');
        if (first >= 0) {
            boolean http = scheme.equals("http") || scheme.equals("https");
            String colonPort = host.substring(http ? first : host.lastIndexOf(':'));
            requirePort(colonPort);
        }
        return unescape(host, Mode.HOST);
    }

    private static String parseIpLiteral(String host) throws ParseException {
        int close = host.lastIndexOf(']');
        if (close < 0) {
            throw new ParseException("missing ']' in host");
        }
        String colonPort = host.substring(close + 1);
        requirePort(colonPort);
        String name = host.substring(1, close);
        int zone = name.indexOf("%25");
        String unescaped = zone < 0
                ? unescape(name, Mode.HOST)
                : unescape(name.substring(0, zone), Mode.HOST) + unescape(name.substring(zone), Mode.ZONE);
        int percent = unescaped.indexOf('%');
        String address = percent < 0 ? unescaped : unescaped.substring(0, percent);
        if (IpAddresses.parse(address) == null || percent == unescaped.length() - 1 && percent >= 0) {
            throw new ParseException("invalid host: ParseAddr(" + GoQuote.quote(unescaped) + "): unable to parse IP");
        }
        if (address.indexOf(':') < 0) {
            throw new ParseException("invalid IP-literal");
        }
        return "[" + unescaped + "]" + colonPort;
    }

    private static void requirePort(String colonPort) throws ParseException {
        if (!optionalPort(colonPort)) {
            throw new ParseException("invalid port " + GoQuote.quote(colonPort) + " after host");
        }
    }

    private static boolean optionalPort(String port) {
        return port.isEmpty() || port.charAt(0) == ':' && port.chars().skip(1).allMatch(Url::asciiDigit);
    }

    // ---- reading ---------------------------------------------------------------------------------------------

    /** {@code u.Hostname()}: the host without port and brackets. */
    public String hostname() {
        int colon = host.lastIndexOf(':');
        String name = colon >= 0 && optionalPort(host.substring(colon)) ? host.substring(0, colon) : host;
        return name.startsWith("[") && name.endsWith("]") ? name.substring(1, name.length() - 1) : name;
    }

    /** {@code u.Port()}: {@code ""} when the host names none. */
    public String port() {
        int colon = host.lastIndexOf(':');
        return colon >= 0 && optionalPort(host.substring(colon)) ? host.substring(colon + 1) : "";
    }

    public boolean absolute() {
        return !scheme.isEmpty();
    }

    /** {@code u.RequestURI()}. */
    public String requestUri() {
        String result;
        if (opaque.isEmpty()) {
            result = escapedPath();
            if (result.isEmpty()) {
                result = "/";
            }
        } else {
            result = opaque.startsWith("//") ? scheme + ":" + opaque : opaque;
        }
        return forceQuery || !rawQuery.isEmpty() ? result + "?" + rawQuery : result;
    }

    /** {@code u.EscapedPath()}. */
    public String escapedPath() {
        if (!rawPath.isEmpty() && validEncoded(rawPath, Mode.PATH) && decodesTo(rawPath, Mode.PATH, path)) {
            return rawPath;
        }
        return path.equals("*") ? "*" : escape(path, Mode.PATH);
    }

    private String escapedFragment() {
        if (!rawFragment.isEmpty() && validEncoded(rawFragment, Mode.FRAGMENT)
                && decodesTo(rawFragment, Mode.FRAGMENT, fragment)) {
            return rawFragment;
        }
        return escape(fragment, Mode.FRAGMENT);
    }

    private static boolean decodesTo(String raw, Mode mode, String decoded) {
        try {
            return unescape(raw, mode).equals(decoded);
        } catch (ParseException e) {
            return false;
        }
    }

    private static boolean validEncoded(String s, Mode mode) {
        return s.chars().allMatch(c -> "!$&'()*+,;=:@[]%".indexOf(c) >= 0 || !shouldEscape(c, mode));
    }

    /** {@code u.ResolveReference(ref)} for a reference parsed from {@code raw}: {@code u.Parse(raw)}. */
    public Url resolve(String raw) throws ParseException {
        Url ref = parse(raw);
        String newScheme = ref.scheme.isEmpty() ? scheme : ref.scheme;
        if (!ref.scheme.isEmpty() || !ref.host.isEmpty() || ref.user != null) {
            return ref.with(newScheme, ref.opaque, ref.user, ref.host, resolvePath(ref.escapedPath(), ""),
                    ref.rawQuery, ref.fragment, ref.rawFragment);
        }
        if (!ref.opaque.isEmpty()) {
            return ref.with(newScheme, ref.opaque, null, "", "", ref.rawQuery, ref.fragment, ref.rawFragment);
        }
        String query = ref.rawQuery;
        String frag = ref.fragment;
        String rawFrag = ref.rawFragment;
        if (ref.path.isEmpty() && !ref.forceQuery && ref.rawQuery.isEmpty()) {
            query = rawQuery;
            if (ref.fragment.isEmpty()) {
                frag = fragment;
                rawFrag = rawFragment;
            }
        }
        if (ref.path.isEmpty() && !opaque.isEmpty()) {
            return ref.with(newScheme, opaque, null, "", "", query, frag, rawFrag);
        }
        return ref.with(newScheme, "", user, host, resolvePath(escapedPath(), ref.escapedPath()), query, frag, rawFrag);
    }

    private Url with(String scheme, String opaque, User user, String host, String escapedPath, String rawQuery,
                     String fragment, String rawFragment) throws ParseException {
        String decoded = unescape(escapedPath, Mode.PATH);
        return new Url(scheme, opaque, user, host, decoded, rawPathFor(decoded, escapedPath), omitHost, forceQuery,
                rawQuery, fragment, rawFragment);
    }

    private static String resolvePath(String base, String ref) {
        String full;
        if (ref.isEmpty()) {
            full = base;
        } else if (ref.charAt(0) != '/') {
            full = base.substring(0, base.lastIndexOf('/') + 1) + ref;
        } else {
            full = ref;
        }
        if (full.isEmpty()) {
            return "";
        }
        StringBuilder dst = new StringBuilder("/");
        boolean first = true;
        String[] elements = full.split("/", -1);
        for (String element : elements) {
            if (element.equals(".")) {
                first = false;
            } else if (element.equals("..")) {
                int slash = dst.lastIndexOf("/");
                dst.setLength(slash >= 1 ? slash : 1);
                first = dst.length() == 1;
            } else {
                if (!first) {
                    dst.append('/');
                }
                dst.append(element);
                first = false;
            }
        }
        String last = elements[elements.length - 1];
        if (last.equals(".") || last.equals("..")) {
            dst.append('/');
        }
        return dst.length() > 1 && dst.charAt(1) == '/' ? dst.substring(1) : dst.toString();
    }

    // ---- rendering -------------------------------------------------------------------------------------------

    @Override
    public String toString() {
        return render(user == null ? null : user.toString());
    }

    /** net/http's {@code stripPassword}: the URL in a client error, with the password hidden. */
    public String withoutPassword() {
        return user == null || user.password() == null ? toString() : render(user.name() + ":***");
    }

    /** The URL without credentials (what a Referer carries). */
    public String withoutUser() {
        return render(null);
    }

    private String render(String userinfo) {
        StringBuilder b = new StringBuilder();
        if (!scheme.isEmpty()) {
            b.append(scheme).append(':');
        }
        if (!opaque.isEmpty()) {
            b.append(opaque);
        } else {
            boolean bare = omitHost && host.isEmpty() && user == null;
            if (!bare && (!scheme.isEmpty() || !host.isEmpty() || user != null)) {
                if (!host.isEmpty() || !path.isEmpty() || user != null) {
                    b.append("//");
                }
                if (userinfo != null) {
                    b.append(userinfo).append('@');
                }
                b.append(escape(host, Mode.HOST));
            }
            String p = escapedPath();
            if (bare && p.startsWith("//")) {
                b.append("%2F");
                p = p.substring(1);
            }
            if (!p.isEmpty() && p.charAt(0) != '/' && !host.isEmpty()) {
                b.append('/');
            }
            if (b.isEmpty()) {
                int slash = p.indexOf('/');
                if ((slash < 0 ? p : p.substring(0, slash)).indexOf(':') >= 0) {
                    b.append("./");
                }
            }
            b.append(p);
        }
        if (forceQuery || !rawQuery.isEmpty()) {
            b.append('?').append(rawQuery);
        }
        if (!fragment.isEmpty()) {
            b.append('#').append(escapedFragment());
        }
        return b.toString();
    }

    // ---- escaping --------------------------------------------------------------------------------------------

    private static boolean asciiLetter(int c) {
        return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z';
    }

    private static boolean asciiDigit(int c) {
        return c >= '0' && c <= '9';
    }

    static String lowerAscii(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            b.append(c >= 'A' && c <= 'Z' ? (char) (c + 32) : c);
        }
        return b.toString();
    }

    private static boolean shouldEscape(int c, Mode mode) {
        if (asciiLetter(c) || asciiDigit(c) || "-_.~".indexOf(c) >= 0) {
            return false;
        }
        return switch (mode) {
            case HOST, ZONE -> "!$&'()*+,;=:[]<>\"".indexOf(c) < 0;
            case PATH -> "$&+,/:;=@".indexOf(c) < 0;
            case USER -> "$&+,;=".indexOf(c) < 0;
            case FRAGMENT -> "$&+,/:;=?@!()*".indexOf(c) < 0;
        };
    }

    private static String escape(String s, Mode mode) {
        StringBuilder b = new StringBuilder(s.length());
        for (byte raw : s.getBytes(StandardCharsets.UTF_8)) {
            int c = raw & 0xff;
            if (shouldEscape(c, mode)) {
                b.append('%').append("0123456789ABCDEF".charAt(c >> 4)).append("0123456789ABCDEF".charAt(c & 15));
            } else {
                b.append((char) c);
            }
        }
        return b.toString();
    }

    private static String unescape(String s, Mode mode) throws ParseException {
        boolean hostLike = mode == Mode.HOST || mode == Mode.ZONE;
        ByteArrayOutputStream out = new ByteArrayOutputStream(s.length());
        byte[] in = s.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < in.length; i++) {
            int c = in[i] & 0xff;
            if (c != '%') {
                if (hostLike && c < 0x80 && shouldEscape(c, mode)) {
                    throw new ParseException("invalid character " + GoQuote.quote(String.valueOf((char) c)) + " in host name");
                }
                out.write(c);
                continue;
            }
            int hi = i + 2 < in.length ? Character.digit(in[i + 1], 16) : -1;
            int lo = i + 2 < in.length ? Character.digit(in[i + 2], 16) : -1;
            String triple = new String(in, i, Math.min(3, in.length - i), StandardCharsets.UTF_8);
            int v = hi << 4 | lo;
            boolean percent = triple.equals("%25");
            boolean refused = hi < 0 || lo < 0
                    || mode == Mode.HOST && hi < 8 && !percent
                    || mode == Mode.ZONE && !percent && v != ' ' && shouldEscape(v, Mode.HOST);
            if (refused) {
                throw new ParseException("invalid URL escape " + GoQuote.quote(triple));
            }
            out.write(v);
            i += 2;
        }
        return out.toString(StandardCharsets.UTF_8);
    }
}
