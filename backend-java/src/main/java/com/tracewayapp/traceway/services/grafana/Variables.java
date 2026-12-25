package com.tracewayapp.traceway.services.grafana;

import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.query.logql.LogQuery;
import com.tracewayapp.traceway.query.promquery.PromQuery;
import com.tracewayapp.traceway.util.Quoting;
import com.tracewayapp.traceway.util.Strings;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import tools.jackson.databind.JsonNode;

/**
 * A dashboard's inputs and template variables. Traceway has no dashboard variables, so a matcher on one is fixed at the
 * selection saved in the export, or dropped.
 */
record Variables(Map<String, String> sources, Map<String, Selection> values) {
    /** A saved selection as string literals: {@code exact} is null when it holds several values. */
    record Selection(String exact, String pattern) {}

    static final Variables NONE = new Variables(Map.of(), Map.of());

    /** A variable ({@code $var}, <code>${var}</code> or {@code [[var]]}) other than the ones already expanded. */
    static final Pattern REFERENCE = Pattern.compile("\\$\\{?[A-Za-z_]\\w*|\\[\\[[A-Za-z_]\\w*(?::[^\\]]+)?\\]\\]");
    private static final Pattern WHOLE_REFERENCE =
            Pattern.compile("\\$(\\w+)|\\$\\{(\\w+)(?::regex)?\\}|\\[\\[(\\w+)(?::regex)?\\]\\]");
    private static final Pattern REGEX_META = Pattern.compile("[\\\\.+*?()|\\[\\]{}^$]");

    static Variables of(GrafanaDocument root) {
        Map<String, String> sources = new HashMap<>();
        Map<String, Selection> values = new HashMap<>();
        for (GrafanaDocument.Input input : orEmpty(root.inputs())) {
            if (input != null && input.type().equals("datasource")) {
                sources.put(input.name(), input.pluginId());
            }
        }
        for (GrafanaDocument.Variable v : orEmpty(root.templating() == null ? null : root.templating().list())) {
            if (v == null) {
                continue;
            }
            if (v.type().equals("datasource")) {
                String plugin = text(v.query());
                if (plugin != null) {
                    sources.put(v.name(), plugin);
                }
                continue;
            }
            Selection selection = v.name().isEmpty() || v.name().startsWith("__") ? null
                    : selection(v.current() == null ? null : v.current().value());
            if (selection != null) {
                values.put(v.name(), selection);
            }
        }
        return new Variables(sources, values);
    }

    static <T> List<T> orEmpty(List<T> list) {
        return list == null ? List.of() : list;
    }

    /** The JSON string, null when the value is absent or anything else. */
    static String text(RawJson raw) {
        JsonNode node = RawJson.treeOrNull(raw);
        if (node == null) {
            return null;
        }
        return node.isNull() ? "" : node.isString() ? node.stringValue(null) : null;
    }

    private static Selection selection(RawJson current) {
        List<String> selected = new ArrayList<>();
        JsonNode node = RawJson.treeOrNull(current);
        if (node != null && node.isArray()) {
            for (JsonNode item : node) {
                if (!item.isString()) {
                    return null;
                }
                selected.add(item.stringValue(null));
            }
        } else if (node != null && node.isString()) {
            selected.add(node.stringValue(null));
        }
        if (selected.isEmpty()
                || selected.stream().anyMatch(s -> s.isEmpty() || s.equals("$__all") || REFERENCE.matcher(s).find())) {
            return null;
        }
        String pattern = selected.stream().map(s -> REGEX_META.matcher(s).replaceAll("\\\\$0"))
                .collect(Collectors.joining("|"));
        return new Selection(selected.size() == 1 ? Quoting.quote(selected.getFirst()) : null, Quoting.quote(pattern));
    }

    /** The variable a text consists of, empty when it is anything else. */
    static String referenceName(String text) {
        Matcher m = WHOLE_REFERENCE.matcher(text);
        if (!m.matches()) {
            return "";
        }
        return m.group(1) != null ? m.group(1) : m.group(2) != null ? m.group(2) : m.group(3);
    }

    /**
     * The plugin a target reads from, empty when the export does not say. The target wins in a mixed panel. A classic
     * export can name an external input or a datasource variable instead of a plugin.
     */
    String datasource(RawJson target, RawJson panel) {
        for (RawJson raw : new RawJson[] {target, panel}) {
            JsonNode node = RawJson.treeOrNull(raw);
            if (node == null) {
                continue;
            }
            String type = node.path("type").asString("");
            String uid = node.isString() ? node.stringValue(null) : node.path("uid").asString("");
            if (!type.isEmpty()) {
                return type.toLowerCase(Locale.ROOT);
            }
            String plugin = sources.getOrDefault(referenceName(uid), "");
            if (!plugin.isEmpty()) {
                return plugin.toLowerCase(Locale.ROOT);
            }
            String name = uid.toLowerCase(Locale.ROOT);
            if (name.equals("loki") || name.equals("prometheus") || name.equals("tempo")) {
                return name;
            }
        }
        return "";
    }

    /** The literal a saved selection puts after the operator that ends {@code before}, null when there is none. */
    String operand(String reference, String before) {
        Selection selected = values.get(referenceName(reference));
        if (selected == null) {
            return null;
        }
        if (before.endsWith("=~") || before.endsWith("!~")) {
            return selected.pattern;
        }
        return before.endsWith("=") ? selected.exact : null;
    }

    /** A query without the variables in its matchers: the matchers left out and the ones fixed at their selection. */
    record Rewritten(String query, List<String> dropped, List<String> pinned) {}

    Rewritten rewriteMatchers(String query) {
        StringBuilder out = new StringBuilder();
        List<String> dropped = new ArrayList<>();
        List<String> pinned = new ArrayList<>();
        Rewritten unchanged = new Rewritten(query, List.of(), List.of());
        for (int i = 0; i < query.length(); ) {
            if (out.length() > PromQuery.MAX_QUERY_LENGTH) {
                return unchanged;
            }
            char c = query.charAt(i);
            int end = i + 1;
            if (QuotedText.opens(c)) {
                end = QuotedText.end(query, i);
            } else if (query.startsWith("${", i)) {
                end = query.indexOf('}', i) + 1;
            } else if (c == '{') {
                int close = selectorEnd(query, i);
                end = close + 1;
                if (close >= 0) {
                    Selector selector = split(query.substring(i + 1, close));
                    if (selector == null) {
                        return unchanged;
                    }
                    if (!selector.dropped.isEmpty() || !selector.pinned.isEmpty()) {
                        out.append('{').append(String.join(", ", selector.kept)).append('}');
                        dropped.addAll(selector.dropped);
                        pinned.addAll(selector.pinned);
                        i = end;
                        continue;
                    }
                }
            }
            if (end == 0) {
                end = query.length();
            }
            out.append(query, i, end);
            i = end;
        }
        return new Rewritten(out.toString(), dropped, pinned);
    }

    /** The brace that closes the one at {@code open}, skipping string literals; -1 without one. */
    private static int selectorEnd(String s, int open) {
        for (int i = open + 1; i < s.length(); ) {
            char c = s.charAt(i);
            if (c == '}') {
                return i;
            }
            i = QuotedText.opens(c) ? QuotedText.end(s, i) : i + 1;
        }
        return -1;
    }

    private record Selector(List<String> kept, List<String> dropped, List<String> pinned) {}

    /** The matchers of a selector body, null when the bound values grow past the longest query. */
    private Selector split(String body) {
        Selector selector = new Selector(new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        int bound = 0;
        int start = 0;
        for (int i = 0; i <= body.length(); ) {
            if (i == body.length() || body.charAt(i) == ',') {
                bound += sort(Strings.trimSpace(body.substring(start, i)), selector);
                if (bound > PromQuery.MAX_QUERY_LENGTH) {
                    return null;
                }
                start = ++i;
            } else {
                i = QuotedText.opens(body.charAt(i)) ? QuotedText.end(body, i) : i + 1;
            }
        }
        return selector;
    }

    /** Puts a matcher where it belongs; answers the length of one fixed at a selection. */
    private int sort(String matcher, Selector selector) {
        if (matcher.isEmpty()) {
            return 0;
        }
        if (!usesVariable(matcher)) {
            selector.kept.add(matcher);
            return 0;
        }
        String bound = bind(matcher);
        if (bound == null) {
            selector.dropped.add(matcher);
            return 0;
        }
        selector.kept.add(bound);
        selector.pinned.add(matcher);
        return bound.length();
    }

    /**
     * Binds only whole matcher operands: formatting arbitrary query text would also change template code, regex captures
     * and Grafana's built-in macros.
     */
    private String bind(String matcher) {
        int open = operandStart(matcher, 0);
        int last = matcher.length() - 1;
        if (open <= 0 || QuotedText.end(matcher, open) != matcher.length() || matcher.charAt(last) != matcher.charAt(open)
                || matcher.length() - open < 3) {
            return null;
        }
        String prefix = Strings.trimSpace(matcher.substring(0, open));
        String operand = operand(matcher.substring(open + 1, last), prefix);
        return operand == null ? null : prefix + operand;
    }

    private static int operandStart(String matcher, int from) {
        for (int i = from; i < matcher.length(); i++) {
            if (QuotedText.opens(matcher.charAt(i))) {
                return i;
            }
        }
        return -1;
    }

    /** Whether the value of a matcher names a variable other than the ones a dashboard query expands. */
    private static boolean usesVariable(String matcher) {
        int open = operandStart(matcher, 0);
        if (open == 0) {
            // A quoted label name comes first.
            open = operandStart(matcher, QuotedText.end(matcher, 0));
        }
        if (open < 0) {
            return false;
        }
        String value = LogQuery.expandVariables(matcher.substring(open, QuotedText.end(matcher, open)),
                Duration.ofMinutes(1), Duration.ofHours(1));
        return REFERENCE.matcher(value).find();
    }
}
