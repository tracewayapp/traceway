package com.tracewayapp.traceway.http;

import java.util.Locale;

/**
 * The target of a request line as {@code url.ParseRequestURI} takes it apart.
 *
 * @param origin   scheme and authority of an absolute target, {@code ""} for a path
 * @param host     of an absolute target, else {@code ""}
 * @param path     unescaped
 * @param rawPath  as sent
 * @param query    as sent
 * @param question whether there is a {@code ?}, even without a query behind it
 */
record RequestTarget(String origin, String host, String path, String rawPath, String query, boolean question) {
    static final String ASTERISK = "*";

    /** Null when Go answers 400. */
    static RequestTarget parse(String method, String target) {
        if (target.equals(ASTERISK)) {
            return new RequestTarget("", "", ASTERISK, ASTERISK, "", false);
        }
        int question = target.indexOf('?');
        String beforeQuery = question < 0 ? target : target.substring(0, question);
        String query = question < 0 ? "" : target.substring(question + 1);
        if (beforeQuery.startsWith("/")) {
            return of("", "", beforeQuery, query, question >= 0);
        }
        String absolute = method.equals("CONNECT") ? "http://" + beforeQuery : beforeQuery;
        // "#" is an ordinary character here, unlike in a URL of a page.
        GoUri uri = GoUri.parse(absolute.replace("#", "%23"));
        if (uri == null || uri.scheme().isEmpty()) {
            return null;
        }
        String rest = absolute.substring(uri.scheme().length() + 1);
        int path = rest.startsWith("//") ? rest.indexOf('/', 2) : 0;
        String rawPath = !uri.opaque().isEmpty() || path < 0 ? "" : rest.substring(path);
        String origin = uri.scheme().toLowerCase(Locale.ROOT) + ":" + rest.substring(0, rest.length() - rawPath.length());
        return of(origin, uri.host(), rawPath, query, question >= 0);
    }

    private static RequestTarget of(String origin, String host, String rawPath, String query, boolean question) {
        try {
            return new RequestTarget(origin, host, GoUrl.pathUnescape(rawPath), rawPath, query, question);
        } catch (GoUrl.EscapeException e) {
            return null;
        }
    }

    /** {@code u.String()} with another path. */
    String withPath(String other) {
        return origin + GoUrl.escapePath(other) + (question ? "?" + query : "");
    }
}
