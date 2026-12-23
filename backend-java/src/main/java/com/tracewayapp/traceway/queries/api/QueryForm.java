package com.tracewayapp.traceway.queries.api;

import com.tracewayapp.traceway.http.BodyErrors;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.GoUrl;
import com.tracewayapp.traceway.queries.QueryError;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The parameters of the URL and, before them, those of the url-encoded body of a POST. */
final class QueryForm {
    private static final Set<String> WITH_BODY = Set.of("POST", "PUT", "PATCH");
    private static final int MAX_PARAMETERS = 10_000;

    private final Map<String, List<String>> values = new HashMap<>();
    /** The first problem found. The rest is read anyway, so that a body that is too large is noticed. */
    private String problem;

    private QueryForm() {}

    /** Throws {@link QueryError} for parameters that cannot be read. */
    static QueryForm of(Ctx c) throws BodyErrors.MaxBytesException {
        QueryForm form = new QueryForm();
        if (WITH_BODY.contains(c.method()) && c.contentType().equalsIgnoreCase("application/x-www-form-urlencoded")) {
            try {
                form.add(new String(c.body(), StandardCharsets.UTF_8));
            } catch (BodyErrors.MaxBytesException e) {
                throw e;
            } catch (IOException e) {
                form.fail(e.getMessage());
            }
        }
        form.add(c.rawQuery());
        if (form.problem != null) {
            throw QueryError.badData("invalid parameters: " + form.problem);
        }
        return form;
    }

    private void fail(String message) {
        if (problem == null) {
            problem = message;
        }
    }

    private void add(String query) {
        if (query == null || query.isEmpty()) {
            return;
        }
        if (query.chars().filter(c -> c == '&').count() + 1 > MAX_PARAMETERS) {
            fail("number of URL query parameters exceeded limit");
            return;
        }
        for (String part : query.split("&")) {
            if (part.indexOf(';') >= 0) {
                fail("invalid semicolon separator in query");
            } else if (!part.isEmpty()) {
                int equals = part.indexOf('=');
                try {
                    String name = GoUrl.queryUnescape(equals < 0 ? part : part.substring(0, equals));
                    String value = equals < 0 ? "" : GoUrl.queryUnescape(part.substring(equals + 1));
                    values.computeIfAbsent(name, _ -> new ArrayList<>()).add(value);
                } catch (GoUrl.EscapeException e) {
                    fail(e.getMessage());
                }
            }
        }
    }

    /** The first value, empty without one. */
    String get(String name) {
        return all(name).stream().findFirst().orElse("");
    }

    List<String> all(String name) {
        return values.getOrDefault(name, List.of());
    }
}
