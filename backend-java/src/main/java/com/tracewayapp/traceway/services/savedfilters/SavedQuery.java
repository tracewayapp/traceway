package com.tracewayapp.traceway.services.savedfilters;

import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.util.Strings;
import com.tracewayapp.traceway.util.UrlText;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** The query string of a page as a saved filter keeps it. */
final class SavedQuery {
    /** The order of the other filters, which is nothing to save by itself. */
    private static final String ORDER = "filterOrder";

    /**
     * The parameters each page knows. Anything else, such as the project id, is dropped, so applying a filter never moves the
     * user to another project.
     */
    private static final Map<String, Set<String>> PAGE_PARAMETERS = Map.of(
            "logs", Set.of("preset", "from", "to", "search", "searchType", "minSeverity", "service", "serviceOp", "traceId",
                    "traceIdOp", "spanId", "spanIdOp", "scopeName", "scopeOp", "body", "bodyOp", "field", "attr", ORDER,
                    "chart", "chartView", "chartAgg"),
            "spans", Set.of("preset", "from", "to", "name", "service", "serviceOp", "kind", "kindOp", "status", "statusOp",
                    "minMs", "maxMs", "trace", "traceIdOp", "field", "attr", ORDER, "chart", "chartView", "chartAgg"));
    private static final String CHIP = "chip";
    private static final int MAX_LENGTH = 8 * 1024;

    private SavedQuery() {}

    static boolean isPage(String page) {
        return PAGE_PARAMETERS.containsKey(page) || SavedChip.pages().contains(page);
    }

    /** The parameters the page knows, in a stable order. */
    static String canonical(String page, String typed) {
        String text = Strings.trimSpace(typed);
        text = text.startsWith("?") ? text.substring(1) : text;
        requireParseable(text);
        Map<String, List<String>> kept = SavedChip.pages().contains(page) ? chips(page, UrlText.parseQuery(text))
                : parameters(PAGE_PARAMETERS.get(page), UrlText.parseQuery(text));
        if (kept.keySet().stream().allMatch(ORDER::equals)) {
            throw ApiException.invalid("There is nothing to save: add a filter, a search or a chart first");
        }
        String query = UrlText.encodeQuery(kept);
        if (query.length() > MAX_LENGTH) {
            throw ApiException.invalid("These filters are too long to save (at most 8 KB)");
        }
        return query;
    }

    private static Map<String, List<String>> chips(String page, Map<String, List<String>> parameters) {
        List<String> typed = parameters.getOrDefault(CHIP, List.of());
        return typed.isEmpty() ? Map.of() : Map.of(CHIP, SavedChip.canonical(page, typed));
    }

    private static Map<String, List<String>> parameters(Set<String> known, Map<String, List<String>> parameters) {
        Map<String, List<String>> kept = new TreeMap<>();
        parameters.forEach((parameter, values) -> {
            List<String> present = values.stream().filter(value -> !value.isEmpty()).toList();
            if (known.contains(parameter) && !present.isEmpty()) {
                kept.put(parameter, present);
            }
        });
        return kept;
    }

    private static void requireParseable(String query) {
        try {
            if (query.indexOf(';') < 0) {
                UrlText.queryUnescape(query);
                return;
            }
        } catch (UrlText.EscapeException e) {
            // Refused below.
        }
        throw ApiException.invalid("Query is not a valid URL query string");
    }
}
