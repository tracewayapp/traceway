package com.tracewayapp.traceway.queries.logquery;

import com.tracewayapp.traceway.queries.promql.labels.Matcher;
import com.tracewayapp.traceway.queries.promquery.DashboardVariables;
import com.tracewayapp.traceway.queries.template.TemplateException;
import com.tracewayapp.traceway.queries.text.GoDuration;
import com.tracewayapp.traceway.queries.text.GoFloat;
import com.tracewayapp.traceway.queries.text.GoRegex;
import com.tracewayapp.traceway.queries.text.GoStrings;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** Parses log queries and range aggregations. Every failure is a {@link LogParseException}. */
final class LogqlParser {
    private static final Pattern LABEL_NAME = Pattern.compile("[a-zA-Z_][a-zA-Z0-9_]*");
    private static final Set<String> STAGES = Set.of("json", "logfmt", "unpack", "regexp", "pattern", "decolorize",
        "line_format", "label_format", "drop", "keep", "unwrap");
    private static final Set<String> COMPARISONS = Set.of("=", "!=", "=~", "!~", "==", ">", ">=", "<", "<=");
    private static final Set<String> LINE_FILTERS = Set.of("|=", "!=", "|~", "!~", "|>", "!>");

    private final String query;
    private final List<LogToken> tokens;
    private int position;
    /** Unwrap is allowed, as only a range aggregation reads it. */
    private boolean inRange;
    /** Dashboard variables that were not expanded are refused where a value is matched. */
    private final boolean dashboard;

    LogqlParser(String query, List<LogToken> tokens, int position, boolean dashboard) {
        this.query = query;
        this.tokens = tokens;
        this.position = position;
        this.dashboard = dashboard;
    }

    static boolean isLabelName(String name) {
        return LABEL_NAME.matcher(name).matches();
    }

    /** Parses a whole query as a log query. */
    static LogExpr parseLog(String query, List<LogToken> tokens) {
        LogqlParser parser = new LogqlParser(query, tokens, 0, false);
        LogExpr expr = parser.wrappedLogExpr();
        if (parser.peek().kind() != LogToken.Kind.END) {
            throw parser.error(parser.peek(), "unexpected " + parser.peek() + " after the log query");
        }
        return expr;
    }

    /** The index of the next token to read. */
    int position() {
        return position;
    }

    private LogParseException error(LogToken token, String message) {
        return new LogParseException(query, token.start(), message);
    }

    private LogToken peek() {
        return peek(0);
    }

    private LogToken peek(int offset) {
        return tokens.get(Math.min(position + offset, tokens.size() - 1));
    }

    private LogToken next() {
        LogToken token = peek();
        if (token.kind() != LogToken.Kind.END) {
            position++;
        }
        return token;
    }

    private boolean skip(String punctuation) {
        boolean found = peek().is(punctuation);
        if (found) {
            position++;
        }
        return found;
    }

    private LogToken expect(String punctuation) {
        LogToken token = next();
        if (!token.is(punctuation)) {
            throw error(token, "expected " + GoStrings.quote(punctuation) + ", found " + token);
        }
        return token;
    }

    private LogToken expectString(String what) {
        LogToken token = next();
        if (token.kind() != LogToken.Kind.STRING) {
            throw error(token, "expected a string for " + what + ", found " + token);
        }
        return token;
    }

    /** A string lines or labels are matched against. A template or label_replace can have variables of its own. */
    private LogToken expectFilter(String what) {
        LogToken token = expectString(what);
        String reference = dashboard ? DashboardVariables.leftover(token.text()) : null;
        if (reference != null) {
            throw error(token, "unknown dashboard variable $" + reference.replaceFirst("^[${\\[]+", ""));
        }
        return token;
    }

    private LogToken expectWord(String what) {
        LogToken token = next();
        if (token.kind() != LogToken.Kind.IDENTIFIER) {
            throw error(token, "expected " + what + ", found " + token);
        }
        return token;
    }

    private GoRegex regex(LogToken token) {
        return checked(token, "invalid regular expression " + GoStrings.quote(token.text()), () -> GoRegex.compile(token.text()));
    }

    private LinePattern pattern(LogToken token) {
        return checked(token, "invalid pattern " + GoStrings.quote(token.text()), () -> LinePattern.parse(token.text()));
    }

    private <T> T checked(LogToken token, String problem, Supplier<T> parse) {
        try {
            return parse.get();
        } catch (GoRegex.SyntaxException | IllegalArgumentException | TemplateException e) {
            throw error(token, problem + ": " + e.getMessage());
        }
    }

    private LogExpr wrappedLogExpr() {
        if (skip("(")) {
            LogExpr expr = wrappedLogExpr();
            expect(")");
            return expr;
        }
        return logExpr();
    }

    private LogExpr logExpr() {
        List<Matcher> matchers = selector();
        List<Stage> stages = new ArrayList<>();
        List<LabelFilter> afterUnwrap = new ArrayList<>();
        Unwrap unwrap = null;
        while (true) {
            LogToken token = peek();
            if (token.kind() == LogToken.Kind.PUNCTUATION && LINE_FILTERS.contains(token.text())) {
                position++;
                LineFilter filter = lineFilter(token.text());
                if (unwrap != null) {
                    throw error(token, "only label filters may follow unwrap");
                }
                stages.add(filter);
            } else if (!skip("|")) {
                return new LogExpr(matchers, stages, unwrap, afterUnwrap);
            } else if (!startsStage()) {
                (unwrap == null ? stages : afterUnwrap).add(cast(alternatives()));
            } else if (unwrap != null) {
                throw error(peek(), "only label filters may follow unwrap");
            } else if (peek().isWord("unwrap")) {
                unwrap = unwrap();
            } else {
                stages.add(stage());
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static <T extends Stage> T cast(LabelFilter filter) {
        return (T) filter;
    }

    private List<Matcher> selector() {
        LogToken open = expect("{");
        List<Matcher> matchers = new ArrayList<>();
        while (!peek().is("}")) {
            matchers.add(matcher());
            if (!skip(",") && !peek().is("}")) {
                throw error(peek(), "expected \",\" or \"}\" in the stream selector, found " + peek());
            }
        }
        position++;
        if (matchers.isEmpty()) {
            throw error(open, "a stream selector needs at least one label matcher");
        }
        if (matchers.stream().allMatch(matcher -> matcher.matches(""))) {
            throw error(open, "queries require at least one regexp or equality matcher that does not have an empty-compatible value. "
                + "For instance, app=~\".*\" does not meet this requirement, but app=~\".+\" will");
        }
        return matchers;
    }

    private Matcher matcher() {
        LogToken name = next();
        if (name.kind() != LogToken.Kind.IDENTIFIER && name.kind() != LogToken.Kind.STRING) {
            throw error(name, "expected a label name, found " + name);
        }
        return matcher(name, next());
    }

    private Matcher matcher(LogToken name, LogToken operator) {
        Matcher.Type type = switch (operator.kind() == LogToken.Kind.PUNCTUATION ? operator.text() : "") {
            case "=" -> Matcher.Type.EQUAL;
            case "!=" -> Matcher.Type.NOT_EQUAL;
            case "=~" -> Matcher.Type.REGEXP;
            case "!~" -> Matcher.Type.NOT_REGEXP;
            default -> throw error(operator, "expected =, !=, =~ or !~ after " + name.text() + ", found " + operator);
        };
        LogToken value = expectFilter("the label value");
        return checked(value, "invalid regular expression " + GoStrings.quote(value.text()),
            () -> new Matcher(type, name.text(), value.text()));
    }

    private LineFilter lineFilter(String operator) {
        List<String> values = new ArrayList<>();
        List<Predicate<String>> tests = new ArrayList<>();
        do {
            if (peek().isWord("ip")) {
                throw error(peek(), "the ip() line filter is not supported");
            }
            LogToken value = expectFilter("the line filter");
            values.add(value.text());
            String kind = operator.endsWith(">") ? "pattern" : "regular expression";
            tests.add(checked(value, "invalid " + kind + " " + GoStrings.quote(value.text()),
                () -> LineFilter.test(operator, value.text())));
        } while (skipWord("or"));
        return new LineFilter(operator, values, tests);
    }

    private boolean skipWord(String word) {
        boolean found = peek().isWord(word);
        if (found) {
            position++;
        }
        return found;
    }

    /** Whether a stage follows. A label named like one, as in {@code | json="x"}, is still filtered. */
    private boolean startsStage() {
        return peek().kind() == LogToken.Kind.IDENTIFIER && STAGES.contains(peek().text()) && !startsComparison();
    }

    private boolean startsComparison() {
        return peek(1).kind() == LogToken.Kind.PUNCTUATION && COMPARISONS.contains(peek(1).text());
    }

    private Stage stage() {
        String name = next().text();
        return switch (name) {
            case "json" -> json();
            case "logfmt" -> logfmt();
            case "unpack" -> new UnpackParser();
            case "decolorize" -> new Decolorize();
            case "regexp" -> regexp();
            case "pattern" -> {
                LogToken value = expectString("pattern");
                LinePattern pattern = pattern(value);
                if (!pattern.hasNames()) {
                    throw error(value, "the pattern " + GoStrings.quote(value.text()) + " captures nothing");
                }
                yield new PatternParser(pattern);
            }
            case "line_format" -> {
                LogToken value = expectString("line_format");
                yield checked(value, "invalid line_format template", () -> LineFormat.parse(value.text()));
            }
            case "label_format" -> labelFormat();
            case "drop" -> new DropLabels(labelItems(name));
            default -> new KeepLabels(labelItems(name));
        };
    }

    private RegexpParser regexp() {
        LogToken value = expectString("regexp");
        RegexpParser parser = RegexpParser.of(regex(value));
        for (var group : parser.groups()) {
            if (!isLabelName(group.getKey())) {
                throw error(value, "invalid capture group name " + GoStrings.quote(group.getKey()));
            }
        }
        if (parser.groups().isEmpty()) {
            throw error(value, "the regular expression " + GoStrings.quote(value.text()) + " has no named capture group");
        }
        return parser;
    }

    private LogfmtParser logfmt() {
        boolean strict = false;
        boolean keepEmpty = false;
        while (peek().is("-") && peek(1).is("-") && peek(2).kind() == LogToken.Kind.IDENTIFIER) {
            LogToken flag = peek(2);
            switch (flag.text()) {
                case "strict" -> strict = true;
                case "keep" -> {
                    // --keep-empty reads as keep - empty.
                    if (!peek(3).is("-") || !peek(4).isWord("empty")) {
                        throw error(flag, "unknown logfmt flag");
                    }
                    keepEmpty = true;
                    position += 2;
                }
                default -> throw error(flag, "unknown logfmt flag --" + flag.text());
            }
            position += 3;
        }
        return new LogfmtParser(extractions(false), strict, keepEmpty);
    }

    private JsonParser json() {
        return JsonParser.of(extractions(true));
    }

    private List<Extraction> extractions(boolean json) {
        List<Extraction> fields = new ArrayList<>();
        while (peek().kind() == LogToken.Kind.IDENTIFIER && !startsUnpipedFilter()) {
            LogToken name = next();
            if (!isLabelName(name.text())) {
                throw error(name, "invalid label name " + GoStrings.quote(name.text()));
            }
            String expression = skip("=") ? expectString("the extraction expression").text() : name.text();
            if (json) {
                checked(name, "invalid JSON expression " + GoStrings.quote(expression), () -> JsonPath.parse(expression));
            }
            fields.add(new Extraction(name.text(), expression));
            if (!skip(",")) {
                break;
            }
        }
        return fields;
    }

    /** Whether a label filter follows a parser without a pipe, which LogQL does not allow. A parameter only takes = and a string. */
    private boolean startsUnpipedFilter() {
        return startsComparison() && !(peek(1).is("=") && peek(2).kind() == LogToken.Kind.STRING);
    }

    private LabelFormat labelFormat() {
        LogTemplates templates = new LogTemplates();
        List<LabelFormat.Assignment> assignments = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        do {
            LogToken name = expectWord("a label name");
            if (!isLabelName(name.text()) || LineLabels.isReserved(name.text())) {
                throw error(name, "invalid label name " + GoStrings.quote(name.text()));
            }
            if (!seen.add(name.text())) {
                throw error(name, "label_format sets " + name.text() + " more than once");
            }
            expect("=");
            LogToken source = next();
            assignments.add(new LabelFormat.Assignment(name.text(), source.text(), switch (source.kind()) {
                case IDENTIFIER -> null;
                case STRING -> checked(source, "invalid label_format template", () -> templates.parse(source.text()));
                default -> throw error(source, "expected a label name or a template, found " + source);
            }));
        } while (skip(","));
        return new LabelFormat(assignments, templates);
    }

    private List<LabelItem> labelItems(String stage) {
        List<LabelItem> items = new ArrayList<>();
        do {
            if (peek(1).is("=") || peek(1).is("!=") || peek(1).is("=~") || peek(1).is("!~")) {
                Matcher matcher = matcher();
                items.add(new LabelItem(matcher.name(), matcher));
            } else {
                items.add(new LabelItem(expectWord("a label name for " + stage).text(), null));
            }
        } while (skip(","));
        return items;
    }

    private Unwrap unwrap() {
        LogToken keyword = next();
        if (!inRange) {
            throw error(keyword, "unwrap can only be used inside a range aggregation such as sum_over_time");
        }
        LogToken label = expectWord("the label to unwrap");
        Units units = switch (label.text()) {
            case "duration", "duration_seconds" -> Units.DURATION;
            case "bytes" -> Units.BYTES;
            default -> Units.NUMBER;
        };
        if (units == Units.NUMBER || !skip("(")) {
            return new Unwrap(label.text(), Units.NUMBER);
        }
        String converted = expectWord("the label to unwrap").text();
        expect(")");
        return new Unwrap(converted, units);
    }

    private LabelFilter alternatives() {
        LabelFilter left = conjunction();
        while (skipWord("or")) {
            left = new LabelFilter.Or(left, conjunction());
        }
        return left;
    }

    private LabelFilter conjunction() {
        LabelFilter left = labelFilter();
        while (true) {
            // Loki also reads filters separated by a space as joined with and.
            boolean isAdjacent = peek().kind() == LogToken.Kind.IDENTIFIER && !peek().text().equals("or") && startsComparison();
            if (!skipWord("and") && !skip(",") && !isAdjacent) {
                return left;
            }
            left = new LabelFilter.And(left, labelFilter());
        }
    }

    private LabelFilter labelFilter() {
        if (skip("(")) {
            LabelFilter inner = alternatives();
            expect(")");
            return inner;
        }
        LogToken name = expectWord("a label filter");
        LogToken operator = next();
        if (operator.kind() != LogToken.Kind.PUNCTUATION || !COMPARISONS.contains(operator.text())) {
            throw error(operator, "expected a comparison after " + name.text() + ", found " + operator);
        }
        if (peek().isWord("ip")) {
            throw error(peek(), "the ip() label filter is not supported");
        }
        if (peek().kind() == LogToken.Kind.STRING) {
            return new LabelFilter.Text(textFilter(name, operator));
        }
        boolean negative = skip("-");
        LogToken value = next();
        if (value.kind() != LogToken.Kind.NUMBER) {
            throw error(value, "expected a value after " + name.text() + " " + operator.text() + ", found " + value);
        }
        if (operator.is("=~") || operator.is("!~")) {
            throw error(operator, operator.text() + " needs a string");
        }
        return number(name.text(), operator.is("=") ? "==" : operator.text(), value, negative);
    }

    private Matcher textFilter(LogToken name, LogToken operator) {
        if (operator.text().startsWith("<") || operator.text().startsWith(">")) {
            throw error(operator, operator.text() + " compares numbers, durations or sizes, not the string " + GoStrings.quote(peek().text()));
        }
        LogToken equality = new LogToken(operator.kind(), "=", operator.start(), operator.end());
        return matcher(name, operator.is("==") ? equality : operator);
    }

    private LabelFilter number(String name, String operator, LogToken token, boolean negative) {
        for (Units units : Units.values()) {
            double value;
            try {
                value = units.parse(token.text());
            } catch (RuntimeException e) {
                continue;
            }
            return new LabelFilter.Number(name, operator, units, negative ? -value : value);
        }
        throw error(token, GoStrings.quote(token.text()) + " is not a number, a duration or a size");
    }

    /** Parses what follows the name of a range aggregation. */
    RangeAggregation rangeAggregation(LogToken name) {
        expect("(");
        double quantile = 0;
        if (name.text().equals("quantile_over_time")) {
            LogToken token = next();
            if (token.kind() != LogToken.Kind.NUMBER) {
                throw error(token, "quantile_over_time takes the quantile first, found " + token);
            }
            Double number = GoFloat.tryParse(token.text());
            if (number == null) {
                throw error(token, "invalid quantile " + GoStrings.quote(token.text()));
            }
            quantile = number;
            expect(",");
        }
        inRange = true;
        LogExpr expr = wrappedLogExpr();
        inRange = false;
        expect("[");
        LogToken range = next();
        if (range.kind() != LogToken.Kind.NUMBER) {
            throw error(range, "expected a range such as 5m, found " + range);
        }
        Long nanos = duration(range);
        if (nanos == null || nanos <= 0) {
            throw error(range, "invalid range " + GoStrings.quote(range.text()));
        }
        expect("]");
        long offset = skipWord("offset") ? offset() : 0;
        expect(")");
        Grouping grouping = peek().isWord("by") || peek().isWord("without") ? grouping() : null;
        RangeAggregation aggregation = new RangeAggregation(name.text(), quantile, expr, nanos, offset, grouping);
        validate(name, aggregation);
        return aggregation;
    }

    private static Long duration(LogToken token) {
        try {
            return token.kind() == LogToken.Kind.NUMBER ? GoDuration.parsePrometheus(token.text()) : null;
        } catch (GoDuration.InvalidException e) {
            return null;
        }
    }

    private long offset() {
        boolean negative = skip("-");
        LogToken token = next();
        Long nanos = duration(token);
        if (nanos == null) {
            throw error(token, "invalid offset " + token);
        }
        return negative ? -nanos : nanos;
    }

    private Grouping grouping() {
        boolean without = next().text().equals("without");
        expect("(");
        List<String> labels = new ArrayList<>();
        while (!skip(")")) {
            LogToken name = next();
            if (name.kind() != LogToken.Kind.IDENTIFIER && name.kind() != LogToken.Kind.STRING) {
                throw error(name, "expected a label name, found " + name);
            }
            if (labels.contains(name.text())) {
                throw error(name, "duplicate grouping label " + GoStrings.quote(name.text()));
            }
            labels.add(name.text());
            if (!peek().is(")")) {
                expect(",");
            }
        }
        return new Grouping(without, labels);
    }

    private void validate(LogToken name, RangeAggregation aggregation) {
        String function = aggregation.function();
        if (function.equals("rate_counter")) {
            throw error(name, "rate_counter is not supported; use rate or sum_over_time");
        }
        RangeAggregation.Value value = RangeAggregation.FUNCTIONS.get(function);
        boolean isUnwrapped = aggregation.expr().unwrap() != null;
        if (!isUnwrapped && value == RangeAggregation.Value.NUMBER) {
            throw error(name, function + " needs an unwrapped value, as in " + function + "({...} | unwrap latency [5m])");
        }
        if (isUnwrapped && value == RangeAggregation.Value.LINES) {
            throw error(name, function + " counts lines and cannot take an unwrapped value");
        }
        if (!(aggregation.parameter() >= 0 && aggregation.parameter() <= 1)) {
            throw error(name, "the quantile must be between 0 and 1");
        }
        long longest = LogQuery.MAX_RANGE.toNanos();
        if (aggregation.range() > longest - Math.abs(aggregation.offset())) {
            throw error(name, "the range and offset of " + function + " exceed the limit; a query may read at most "
                + GoDuration.format(longest));
        }
        if (aggregation.grouping() != null && !isUnwrapped && !aggregation.isAbsence()) {
            throw error(name, "grouping is only allowed on range aggregations of unwrapped values; group with sum by (...) instead");
        }
    }
}
