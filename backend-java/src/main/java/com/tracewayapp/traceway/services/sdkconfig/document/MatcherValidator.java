package com.tracewayapp.traceway.services.sdkconfig.document;

import com.tracewayapp.traceway.util.Strings;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** The rules of a trigger step's matcher tree. One instance counts the nodes of one tree. */
final class MatcherValidator {
    private static final int MAX_DEPTH = 8;
    private static final int MAX_NODES = 50;
    private static final int MAX_EVENT_BYTES = 256;

    private static final Pattern ROUTE_PARAMETER = Pattern.compile("\\{[A-Za-z_][A-Za-z0-9_]*\\}");
    private static final Pattern SELECTOR = selector();

    private int nodes;

    /**
     * An unquoted attribute value must be a CSS identifier, like a class or id: {@code element.matches} throws on
     * {@code [data-step=2]}, and the SDK would then never match the step.
     */
    private static Pattern selector() {
        String space = "[\\t\\n\\f\\r ]";
        String identifier = "(?:-?[A-Za-z_]|--)[A-Za-z0-9_-]*+";
        String atom = "(?:[.#]" + identifier + "|\\[" + identifier + "(?:[~|^$*]?=(?:\"[^\"\\r\\n]*+\"|'[^'\\r\\n]*+'|"
                + identifier + "))?\\])";
        String compound = "(?:(?:[A-Za-z][A-Za-z0-9_-]*+|\\*)" + atom + "*+|" + atom + "++)";
        return Pattern.compile(space + "*+" + compound + "(?:(?:" + space + "*+[>+~]" + space + "*+|" + space + "++)"
                + compound + ")*+" + space + "*+");
    }

    void validate(Matcher matcher) throws InvalidDocumentException {
        validate(matcher, 0);
    }

    private void validate(Matcher matcher, int depth) throws InvalidDocumentException {
        if (depth > MAX_DEPTH || ++nodes > MAX_NODES) {
            throw new InvalidDocumentException("matcher is nested too deeply or has too many conditions");
        }
        boolean isCondition = !matcher.key().isEmpty() || !matcher.op().isEmpty();
        // An empty list is dropped when the rule is stored, leaving a matcher of no form at all.
        if (isEmptyList(matcher.all()) || isEmptyList(matcher.any())) {
            throw new InvalidDocumentException("all and any need at least one matcher");
        }
        long forms = Stream.of(matcher.event() != null, isCondition, matcher.all() != null, matcher.any() != null,
                matcher.not() != null).filter(present -> present).count();
        if (forms != 1) {
            throw new InvalidDocumentException("a matcher is a condition (key, op) or exactly one of all, any, not");
        }
        if (matcher.event() != null) {
            validate(matcher.event());
        } else if (matcher.not() != null) {
            validate(matcher.not(), depth + 1);
        } else if (matcher.all() != null || matcher.any() != null) {
            for (Matcher child : matcher.all() != null ? matcher.all() : matcher.any()) {
                if (child == null) {
                    throw new InvalidDocumentException("matcher lists cannot contain null");
                }
                validate(child, depth + 1);
            }
        } else if (matcher.key().isEmpty()) {
            throw new InvalidDocumentException("a condition needs a key");
        } else {
            ConditionValidator.validate(matcher.key(), matcher.op(), matcher.value(), matcher.values());
        }
    }

    private static boolean isEmptyList(List<Matcher> list) {
        return list != null && list.isEmpty();
    }

    private static void validate(BrowserEventMatcher event) throws InvalidDocumentException {
        String value = event.value();
        if (Strings.utf8Length(value) > MAX_EVENT_BYTES || Strings.trimSpace(value).isEmpty()) {
            throw new InvalidDocumentException("event value must be 1-" + MAX_EVENT_BYTES + " characters");
        }
        if (!List.of("", "exact", "contains").contains(event.mode())) {
            throw new InvalidDocumentException("event mode must be exact or contains");
        }
        switch (event.type()) {
            case "click", "hover" -> validateSelector(value);
            case "navigation" -> validatePath(value);
            case "log" -> { }
            default -> throw new InvalidDocumentException("event type must be click, hover, navigation or log");
        }
    }

    private static void validateSelector(String selector) throws InvalidDocumentException {
        if (containsAny(selector, ":,\\") || !SELECTOR.matcher(selector).matches()) {
            throw new InvalidDocumentException("selectors support tags, ids, classes, attributes and combinators, without "
                    + "pseudo-classes or selector lists; quote an attribute value that is not a name, e.g. [data-step=\"2\"]");
        }
    }

    private static void validatePath(String path) throws InvalidDocumentException {
        if (!path.startsWith("/") || containsAny(path, "?#*")) {
            throw new InvalidDocumentException("navigation uses a pathname with optional {parameter} segments");
        }
        for (String segment : path.split("/")) {
            if (containsAny(segment, "{}") && !ROUTE_PARAMETER.matcher(segment).matches()) {
                throw new InvalidDocumentException("invalid route parameter");
            }
        }
    }

    private static boolean containsAny(String text, String characters) {
        return characters.chars().anyMatch(c -> text.indexOf(c) >= 0);
    }
}
