package com.tracewayapp.traceway.queries.tracequery;

import com.tracewayapp.traceway.queries.text.GoRegex;
import com.tracewayapp.traceway.queries.text.GoStrings;
import com.tracewayapp.traceway.queries.tracequery.FieldExpr.Binary;
import com.tracewayapp.traceway.queries.tracequery.FieldExpr.Literal;
import com.tracewayapp.traceway.queries.tracequery.FieldExpr.Reference;
import com.tracewayapp.traceway.queries.tracequery.FieldExpr.Unary;
import com.tracewayapp.traceway.queries.tracequery.Pipeline.Stage;
import com.tracewayapp.traceway.queries.tracequery.SpanMetric.Comparison;
import com.tracewayapp.traceway.queries.tracequery.SpanMetric.Window;
import com.tracewayapp.traceway.queries.tracequery.TraceqlToken.Kind;
import com.tracewayapp.traceway.queries.tracequery.TraceqlToken.Name;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/** Recursive descent over the tokens of a query. */
final class TraceqlParser {
    private static final Set<String> AGGREGATES = Set.of("count", "avg", "min", "max", "sum");
    private static final Set<String> RANKINGS = Set.of("topk", "bottomk");
    private static final Set<String> RELATIONS = Set.of(">", "<", ">>", "<<", "~");
    private static final int MAX_COMPARED_VALUES = 1000;
    private static final Literal MIN_INTEGER = new Literal(new TraceValue.Int(Long.MIN_VALUE));

    private static final Map<String, TraceValue> WORDS = Map.ofEntries(
        Map.entry("true", new TraceValue.Flag(true)), Map.entry("false", new TraceValue.Flag(false)), Map.entry("nil", TraceValue.MISSING),
        Map.entry("unset", new TraceValue.Status(0)), Map.entry("ok", new TraceValue.Status(1)), Map.entry("error", new TraceValue.Status(2)),
        Map.entry("unspecified", new TraceValue.Kind(0)), Map.entry("internal", new TraceValue.Kind(1)),
        Map.entry("server", new TraceValue.Kind(2)), Map.entry("client", new TraceValue.Kind(3)),
        Map.entry("producer", new TraceValue.Kind(4)), Map.entry("consumer", new TraceValue.Kind(5)));

    private final List<TraceqlToken> tokens;
    private int at;

    private TraceqlParser(List<TraceqlToken> tokens) {
        this.tokens = tokens;
    }

    /** Throws {@link TraceqlException}. */
    static TraceqlQuery parse(String query) {
        return new TraceqlParser(TraceqlLexer.lex(query)).query();
    }

    private TraceqlToken peek() {
        return peek(0);
    }

    private TraceqlToken peek(int ahead) {
        return tokens.get(Math.min(at + ahead, tokens.size() - 1));
    }

    private TraceqlToken next() {
        TraceqlToken token = tokens.get(at);
        if (token.kind() != Kind.END) {
            at++;
        }
        return token;
    }

    private static TraceqlException error(TraceqlToken token, String message) {
        String where = token.kind() == Kind.END ? "at the end of the query"
            : "at position " + token.position() + " near " + GoStrings.quote(token.text());
        return new TraceqlException("parse error " + where + ": " + message);
    }

    private void expect(String operator) {
        TraceqlToken token = next();
        if (!token.is(operator)) {
            throw error(token, "expected " + GoStrings.quote(operator));
        }
    }

    /** Takes the operator when it comes next. */
    private boolean accept(String operator) {
        if (!peek().is(operator)) {
            return false;
        }
        next();
        return true;
    }

    private TraceqlQuery query() {
        if (peek().kind() == Kind.END) {
            throw new TraceqlException("the query is empty");
        }
        Pipeline pipeline = pipeline();
        SpanMetric metric = null;
        TraceqlQuery.Ranking ranking = null;
        if (peek().is("|") && isMetric(peek(1))) {
            next();
            metric = metric();
            if (peek().is("|") && isRanking(peek(1))) {
                next();
                ranking = ranking(metric);
            }
        }
        if (peek().isWord("with")) {
            hints();
        }
        if (peek().kind() != Kind.END) {
            throw error(peek(), "unexpected " + GoStrings.quote(peek().text()));
        }
        return new TraceqlQuery(pipeline, metric, ranking, Map.of());
    }

    private static boolean isMetric(TraceqlToken token) {
        return token.kind() == Kind.WORD && MetricFunction.of(token.text()) != null;
    }

    private static boolean isRanking(TraceqlToken token) {
        return token.kind() == Kind.WORD && RANKINGS.contains(token.text());
    }

    /** Reads with(key=value, ...): hints for Tempo's planner, which mean nothing here. */
    private void hints() {
        next();
        expect("(");
        while (!peek().is(")")) {
            TraceqlToken name = next();
            if (name.kind() != Kind.WORD) {
                throw error(name, "expected a hint name");
            }
            expect("=");
            TraceqlToken value = next();
            if (value.kind() == Kind.END || value.kind() == Kind.OPERATOR) {
                throw error(value, "expected a hint value");
            }
            if (!accept(",")) {
                break;
            }
        }
        expect(")");
    }

    private boolean atPipelineEnd() {
        TraceqlToken token = peek();
        return token.kind() == Kind.END || token.is(")") || token.isWord("with")
            || token.is("|") && (isMetric(peek(1)) || isRanking(peek(1)));
    }

    private Pipeline pipeline() {
        if (!startsSpanset()) {
            throw error(peek(), "a query starts with a spanset filter such as { }");
        }
        List<Stage> stages = new ArrayList<>();
        stages.add(stage());
        while (!atPipelineEnd()) {
            if (!peek().is("|")) {
                throw error(peek(), "expected | between pipeline stages");
            }
            next();
            stages.add(stage());
        }
        return new Pipeline(List.copyOf(stages));
    }

    private Stage stage() {
        TraceqlToken token = peek();
        if (token.isWord("by")) {
            next();
            expect("(");
            FieldExpr expr = field();
            expect(")");
            return new Pipeline.GroupBy(expr);
        }
        if (token.isWord("select")) {
            next();
            attributes();
            return new Pipeline.Listing();
        }
        if (token.isWord("coalesce")) {
            next();
            expect("(");
            expect(")");
            return new Pipeline.Coalesce();
        }
        if (startsSpanset()) {
            return new Pipeline.Selection(spanset());
        }
        FieldExpr left = scalar();
        TraceqlToken operator = next();
        if (operator.kind() != Kind.OPERATOR || !ValueMath.isComparison(operator.text()) || operator.text().endsWith("~")) {
            throw error(operator, "expected a comparison after the aggregate");
        }
        return new Pipeline.Having(operator.text(), left, scalar());
    }

    /** Whether a filter comes next, possibly behind opening parentheses. */
    private boolean startsSpanset() {
        int ahead = 0;
        while (peek(ahead).is("(")) {
            ahead++;
        }
        return peek(ahead).is("{");
    }

    private SpansetExpr spanset() {
        SpansetExpr left = relation();
        while (peek().is("&&") || peek().is("||")) {
            String operator = next().text();
            left = new SpansetExpr.Combined(operator, left, relation());
        }
        return left;
    }

    /** The relation of a structural operator without its negation or union sign. */
    static String relationOf(String operator) {
        return operator.startsWith("!") || operator.startsWith("&") ? operator.substring(1) : operator;
    }

    private SpansetExpr relation() {
        SpansetExpr left = spansetTerm();
        while (peek().kind() == Kind.OPERATOR && RELATIONS.contains(relationOf(peek().text()))) {
            String operator = next().text();
            left = new SpansetExpr.Combined(operator, left, spansetTerm());
        }
        return left;
    }

    private SpansetExpr spansetTerm() {
        TraceqlToken token = next();
        if (token.is("{")) {
            if (accept("}")) {
                return SpansetExpr.Filter.of(null);
            }
            FieldExpr condition = field();
            expect("}");
            return SpansetExpr.Filter.of(condition);
        }
        if (token.is("(")) {
            Pipeline pipeline = pipeline();
            expect(")");
            boolean isPlain = pipeline.stages().size() == 1;
            return isPlain && pipeline.stages().getFirst() instanceof Pipeline.Selection(SpansetExpr expr) ? expr
                : new SpansetExpr.Nested(pipeline);
        }
        throw error(token, "expected a spanset filter { ... }");
    }

    private FieldExpr leftToRight(Supplier<FieldExpr> operand, String... operators) {
        FieldExpr left = operand.get();
        while (peek().kind() == Kind.OPERATOR && List.of(operators).contains(peek().text())) {
            String operator = next().text();
            left = new Binary(operator, left, operand.get());
        }
        return left;
    }

    /** Tempo gives && and || the same precedence, here and between spansets. */
    private FieldExpr field() {
        return leftToRight(this::comparison, "&&", "||");
    }

    private FieldExpr comparison() {
        FieldExpr left = sum();
        TraceqlToken operator = peek();
        if (operator.kind() != Kind.OPERATOR || !ValueMath.isComparison(operator.text())) {
            return left;
        }
        next();
        FieldExpr right = sum();
        if (operator.is("=") || operator.is("!=")) {
            return withPlainTraceId(new Binary(operator.text(), left, right));
        }
        return operator.text().endsWith("~") ? new Binary(operator.text(), left, right, regex(operator, right))
            : new Binary(operator.text(), left, right);
    }

    private static GoRegex regex(TraceqlToken operator, FieldExpr pattern) {
        if (!(pattern instanceof Literal(TraceValue.Text(String source)))) {
            throw error(operator, operator.text() + " takes a string regular expression on its right");
        }
        try {
            return GoRegex.anchored(source);
        } catch (GoRegex.SyntaxException e) {
            throw error(operator, "invalid regular expression " + GoStrings.quote(source) + ": " + e.getMessage());
        }
    }

    /** Trace ids are compared the way they are stored, both in SQL and on the spans. */
    private static Binary withPlainTraceId(Binary comparison) {
        FieldExpr.AttributeTest test = comparison.attributeTest();
        if (test == null || !test.attribute().isIntrinsic(Intrinsic.TRACE_ID) || !(test.value() instanceof TraceValue.Text(String id))) {
            return comparison;
        }
        String plain = com.tracewayapp.traceway.util.GoStrings.trimSpace(id).replace("-", "").toLowerCase(Locale.ROOT);
        return new Binary(comparison.operator(), new Reference(test.attribute()), new Literal(new TraceValue.Text(plain)));
    }

    private FieldExpr sum() {
        return leftToRight(this::product, "+", "-");
    }

    private FieldExpr product() {
        return leftToRight(this::power, "*", "/", "%");
    }

    private FieldExpr power() {
        FieldExpr left = unary();
        return accept("^") ? new Binary("^", left, power()) : left;
    }

    private FieldExpr unary() {
        TraceqlToken token = peek();
        if (!token.is("!") && !token.is("-")) {
            return term();
        }
        next();
        if (token.is("-") && peek().kind() == Kind.MIN_INTEGER) {
            next();
            return MIN_INTEGER;
        }
        FieldExpr operand = unary();
        if (token.is("-") && operand instanceof Literal(TraceValue.Numeric number)) {
            return new Literal(negated(token, number));
        }
        return new Unary(token.text(), operand);
    }

    private static TraceValue negated(TraceqlToken token, TraceValue.Numeric number) {
        return switch (number) {
            case TraceValue.Int(long value) when value != Long.MIN_VALUE -> new TraceValue.Int(-value);
            case TraceValue.Elapsed(long nanos) when nanos != Long.MIN_VALUE -> new TraceValue.Elapsed(-nanos);
            case TraceValue.Decimal(double value) -> new TraceValue.Decimal(-value);
            default -> throw error(token, "integer out of range");
        };
    }

    private FieldExpr term() {
        TraceqlToken token = next();
        if (token.is("(")) {
            FieldExpr expr = field();
            expect(")");
            return expr;
        }
        return switch (token.kind()) {
            case LITERAL -> new Literal(token.literal());
            case ATTRIBUTE -> new Reference(attribute(token));
            case WORD -> {
                TraceValue value = WORDS.get(token.text());
                Intrinsic intrinsic = Intrinsic.bare(token.text());
                if (value == null && intrinsic == null) {
                    throw error(token, "unknown identifier; an attribute is written with its scope, such as span." + token.text() + " or ."
                        + token.text());
                }
                yield value != null ? new Literal(value) : new Reference(Attribute.of(intrinsic, token.text()));
            }
            default -> throw error(token, "expected a value or an attribute");
        };
    }

    private static Attribute attribute(TraceqlToken token) {
        Name name = (Name) token.content();
        Intrinsic intrinsic = name.isIntrinsic() ? Intrinsic.scoped(name.scope(), name.name()) : null;
        if (name.isIntrinsic() && intrinsic == null) {
            throw error(token, "unknown intrinsic " + token.text());
        }
        return new Attribute(name.scope(), name.name(), intrinsic, token.text());
    }

    /** An aggregate, a number, a duration, or arithmetic over them. */
    private FieldExpr scalar() {
        return leftToRight(() -> leftToRight(this::scalarTerm, "*", "/"), "+", "-");
    }

    private FieldExpr scalarTerm() {
        TraceqlToken token = next();
        if (token.kind() == Kind.WORD && AGGREGATES.contains(token.text())) {
            expect("(");
            FieldExpr operand = token.text().equals("count") ? null : field();
            expect(")");
            return new FieldExpr.Aggregate(token.text(), operand);
        }
        if (token.literal() instanceof TraceValue.Numeric number) {
            return new Literal(number);
        }
        if (token.is("-")) {
            if (peek().kind() == Kind.MIN_INTEGER) {
                next();
                return MIN_INTEGER;
            }
            return new Unary("-", scalarTerm());
        }
        if (token.is("(")) {
            FieldExpr expr = scalar();
            expect(")");
            return expr;
        }
        throw error(token, "expected a spanset filter, an aggregate such as count() or avg(duration), by(), select() or coalesce()");
    }

    private List<Attribute> attributes() {
        expect("(");
        List<Attribute> attributes = new ArrayList<>();
        do {
            attributes.add(attributeArgument());
        } while (accept(","));
        expect(")");
        return attributes;
    }

    private Attribute attributeArgument() {
        TraceqlToken token = next();
        if (token.kind() == Kind.ATTRIBUTE) {
            return attribute(token);
        }
        Intrinsic intrinsic = token.kind() == Kind.WORD ? Intrinsic.bare(token.text()) : null;
        if (intrinsic == null) {
            throw error(token, "expected an attribute, such as duration or span.http.response.body.size");
        }
        return Attribute.of(intrinsic, token.text());
    }

    private SpanMetric metric() {
        TraceqlToken token = next();
        MetricFunction function = MetricFunction.of(token.text());
        expect("(");
        if (function == MetricFunction.COMPARE) {
            return new SpanMetric(function, null, List.of(), List.of(), comparison(token));
        }
        Attribute measured = null;
        List<Double> quantiles = List.of();
        if (function != MetricFunction.RATE && function != MetricFunction.COUNT) {
            measured = attributeArgument();
            if (measured.isOfEvent() || measured.isOfLink()) {
                throw error(token, "metrics cannot aggregate event or link attributes");
            }
            if (function == MetricFunction.QUANTILE) {
                quantiles = quantiles();
            }
        }
        expect(")");
        return new SpanMetric(function, measured, quantiles, peek().isWord("by") ? groupBy(token) : List.of(), null);
    }

    private List<Double> quantiles() {
        List<Double> quantiles = new ArrayList<>();
        while (accept(",")) {
            TraceqlToken token = next();
            double value = switch (token.literal()) {
                case TraceValue.Decimal(double number) -> number;
                case TraceValue.Int(long number) -> number;
                case null, default -> throw error(token, "expected a quantile between 0 and 1");
            };
            if (value < 0 || value > 1) {
                throw error(token, "a quantile is between 0 and 1");
            }
            if (!quantiles.contains(value)) {
                quantiles.add(value);
            }
        }
        if (quantiles.isEmpty()) {
            throw error(peek(), "quantile_over_time takes at least one quantile, such as quantile_over_time(duration, .9)");
        }
        return quantiles;
    }

    private List<Attribute> groupBy(TraceqlToken function) {
        next();
        List<Attribute> attributes = attributes();
        Set<String> seen = new HashSet<>();
        for (Attribute attribute : attributes) {
            if (attribute.isOfEvent() || attribute.isOfLink()) {
                throw error(function, "metrics cannot group by event or link attributes");
            }
            if (!seen.add(attribute.text())) {
                throw error(function, "duplicate grouping attribute " + attribute.text());
            }
        }
        return attributes;
    }

    /** The arguments of compare(), after its opening parenthesis. */
    private Comparison comparison(TraceqlToken function) {
        if (!(spansetTerm() instanceof SpansetExpr.Filter selection)) {
            throw error(peek(), "compare takes one spanset filter, such as compare({ status = error })");
        }
        long[] arguments = {SpanMetric.DEFAULT_COMPARED_VALUES, 0, 0};
        int count = 0;
        while (accept(",")) {
            TraceqlToken token = next();
            if (count == arguments.length || !(token.literal() instanceof TraceValue.Int(long number))) {
                throw error(token, "compare takes a filter, then optionally the values to keep per attribute and a window's start and end"
                    + " in Unix nanoseconds");
            }
            if (count == 0 && (number < 1 || number > MAX_COMPARED_VALUES)) {
                throw error(token, "the number of values to keep is between 1 and " + MAX_COMPARED_VALUES);
            }
            arguments[count++] = number;
        }
        if (count == 2 || arguments[2] < arguments[1]) {
            throw error(peek(), "compare takes an ordered start and end, or neither");
        }
        expect(")");
        if (peek().isWord("by")) {
            throw error(peek(), function.text() + " groups by every attribute itself and takes no by()");
        }
        return new Comparison(selection, (int) arguments[0], count == 3 ? new Window(arguments[1], arguments[2]) : null);
    }

    private TraceqlQuery.Ranking ranking(SpanMetric metric) {
        TraceqlToken token = next();
        if (metric.function() == MetricFunction.COMPARE) {
            throw error(token, "compare() keeps its own top values per attribute and takes no " + token.text());
        }
        expect("(");
        TraceqlToken count = next();
        if (!(count.literal() instanceof TraceValue.Int(long number)) || number <= 0) {
            throw error(count, token.text() + " takes a positive whole number");
        }
        expect(")");
        return new TraceqlQuery.Ranking(token.isWord("topk"), (int) Math.min(number, Integer.MAX_VALUE));
    }
}
