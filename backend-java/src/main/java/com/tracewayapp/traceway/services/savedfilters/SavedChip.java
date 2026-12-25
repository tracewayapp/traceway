package com.tracewayapp.traceway.services.savedfilters;

import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.util.Strings;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.core.JacksonException;

/**
 * A condition in the filter bar of a page without a URL parameter for each filter.
 *
 * @param kind {@code text} for the search text, {@code field} for a filter of the page, {@code attr} for an attribute
 */
record SavedChip(String kind, String key, String value, @OmitEmpty String op) {
    private static final String TEXT = "text";
    /** Stands for the attributes, which have keys of their own. */
    private static final String ATTRIBUTES = "@";

    /** What each page can be filtered by. */
    private static final Map<String, Set<String>> FIELDS = Map.ofEntries(
            Map.entry("ai-traces", Set.of(TEXT, "rootFilter")),
            Map.entry("ai-conversations", Set.of(TEXT, "flagged", "model", "tool", "userId")),
            Map.entry("ai-users", Set.of(TEXT)),
            Map.entry("dashboards", Set.of("release", "os", "country", "server")),
            Map.entry("endpoints", Set.of(TEXT, "methodFilter", "rootFilter")),
            Map.entry("endpoint-traces", Set.of(TEXT, ATTRIBUTES)),
            Map.entry("issues", Set.of(TEXT, "searchType")),
            Map.entry("monitors", Set.of(TEXT, "type")),
            Map.entry("monitor-results", Set.of("result")),
            Map.entry("post-mortems", Set.of(TEXT, "tags")),
            Map.entry("notification-history", Set.of(TEXT)),
            Map.entry("on-call-pages", Set.of("status")),
            Map.entry("profiles", Set.of(TEXT)),
            Map.entry("profile-labels", Set.of(ATTRIBUTES)),
            Map.entry("sessions", Set.of(TEXT, "ruleId", "triggerId", ATTRIBUTES)),
            Map.entry("slos", Set.of(TEXT, "kind")),
            Map.entry("tasks", Set.of(TEXT, "rootFilter")),
            Map.entry("visitor-paths", Set.of(ATTRIBUTES)));

    static Set<String> pages() {
        return FIELDS.keySet();
    }

    /** The chips in their order, each written in one way; refuses any that the page cannot show. */
    static List<String> canonical(String page, List<String> typed) {
        Set<String> fields = FIELDS.get(page);
        Set<String> seen = new HashSet<>();
        List<String> chips = new ArrayList<>();
        for (String text : typed) {
            SavedChip chip = parse(text);
            boolean isAttribute = chip.kind.equals("attr");
            String field = isAttribute ? ATTRIBUTES : chip.key;
            if (!chip.isComplete() || !fields.contains(field) || !isAttribute && !seen.add(field)) {
                throw invalid();
            }
            chips.add(Json.encodeString(chip));
        }
        return chips;
    }

    private static SavedChip parse(String text) {
        try {
            SavedChip chip = Json.decode(text, SavedChip.class);
            if (chip != null) {
                return chip;
            }
        } catch (JacksonException e) {
            // Refused below.
        }
        throw invalid();
    }

    private boolean isComplete() {
        return !isBlank(key) && switch (kind) {
            case "attr" -> switch (op) {
                case "=", "!=", "~=", "!~=" -> true;
                case "?=", "!?=" -> value.isEmpty();
                default -> false;
            };
            case TEXT, "field" -> kind.equals(TEXT) == key.equals(TEXT) && !key.equals(ATTRIBUTES) && op.isEmpty()
                    && !isBlank(value);
            default -> false;
        };
    }

    private static boolean isBlank(String text) {
        return Strings.trimSpace(text).isEmpty();
    }

    private static ApiException invalid() {
        return ApiException.invalid("Invalid condition for this page");
    }
}
