package com.tracewayapp.traceway.query.api;

import com.tracewayapp.traceway.query.QueryError;
import com.tracewayapp.traceway.util.UrlText;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/** The parameters of a request to the Prometheus or Loki API: those of a url-encoded body, then those of the URL. */
public final class QueryForm {
    private static final int MAX_PARAMETERS = 10_000;

    private final Map<String, List<String>> values = new HashMap<>();

    /**
     * @param body what a POST sent as a form, empty when it sent none
     * @param query the part of the URL after its question mark, null without one
     */
    public static QueryForm of(String body, @Nullable String query) {
        QueryForm form = new QueryForm();
        form.add(body);
        form.add(query == null ? "" : query);
        return form;
    }

    private QueryForm() {}

    /** Also for what goes wrong while the parameters are received. */
    public static QueryError unreadable(String problem) {
        return QueryError.badData("invalid parameters: " + problem);
    }

    private void add(String encoded) {
        if (encoded.chars().filter(c -> c == '&').count() >= MAX_PARAMETERS) {
            throw unreadable("number of URL query parameters exceeded limit");
        }
        for (String part : encoded.split("&")) {
            if (part.indexOf(';') >= 0) {
                throw unreadable("invalid semicolon separator in query");
            }
            if (!part.isEmpty()) {
                addParameter(part);
            }
        }
    }

    private void addParameter(String part) {
        int equals = part.indexOf('=');
        try {
            String name = UrlText.queryUnescape(equals < 0 ? part : part.substring(0, equals));
            String value = equals < 0 ? "" : UrlText.queryUnescape(part.substring(equals + 1));
            values.computeIfAbsent(name, _ -> new ArrayList<>()).add(value);
        } catch (UrlText.EscapeException e) {
            throw unreadable(e.getMessage());
        }
    }

    /** The first value, empty without one. */
    public String get(String name) {
        return all(name).stream().findFirst().orElse("");
    }

    public boolean has(String name) {
        return !get(name).isEmpty();
    }

    public List<String> all(String name) {
        return values.getOrDefault(name, List.of());
    }
}
