package com.tracewayapp.traceway.queries.promql.parser;

import com.tracewayapp.traceway.queries.promql.labels.Label;
import com.tracewayapp.traceway.queries.promql.labels.Labels;
import com.tracewayapp.traceway.queries.promql.labels.LabelsBuilder;
import com.tracewayapp.traceway.queries.promql.labels.Matcher;
import com.tracewayapp.traceway.queries.promql.parser.Expr.Aggregate;
import com.tracewayapp.traceway.queries.promql.parser.Expr.Binary;
import com.tracewayapp.traceway.queries.promql.parser.Expr.Call;
import com.tracewayapp.traceway.queries.promql.parser.Expr.DurationExpr;
import com.tracewayapp.traceway.queries.promql.parser.Expr.MatrixSelector;
import com.tracewayapp.traceway.queries.promql.parser.Expr.NumberLiteral;
import com.tracewayapp.traceway.queries.promql.parser.Expr.Paren;
import com.tracewayapp.traceway.queries.promql.parser.Expr.StringLiteral;
import com.tracewayapp.traceway.queries.promql.parser.Expr.Subquery;
import com.tracewayapp.traceway.queries.promql.parser.Expr.Unary;
import com.tracewayapp.traceway.queries.promql.parser.Expr.VectorSelector;
import com.tracewayapp.traceway.queries.promql.parser.Grammar.Operands;
import com.tracewayapp.traceway.queries.promql.parser.Grammar.Symbol;
import com.tracewayapp.traceway.queries.text.GoDuration;
import com.tracewayapp.traceway.queries.text.GoFloat;
import com.tracewayapp.traceway.queries.text.GoRegex;
import com.tracewayapp.traceway.queries.text.GoMath;
import com.tracewayapp.traceway.queries.text.GoStrings;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Parses PromQL. The parser runs once: it keeps the state of one query. Every problem is recorded and the first one is
 * reported, so a production that fails still leaves something behind for the rest of the query to be parsed around.
 */
public final class PromqlParser implements Grammar.Actions {
    private final String input;
    private final ParserOptions options;
    private final Lexer lexer;
    private final SeriesParser series = new SeriesParser(this);

    private TokenType startSymbol;
    private boolean atEnd;
    private Item lookahead = Item.NONE;
    private int lastClosing;
    private Object result;
    private ParseException firstError;

    /** A described series, for the tests of the engine. */
    public record SeriesDescription(Labels labels, List<SequenceValue> values) {}

    private PromqlParser(String input, ParserOptions options, TokenType startSymbol) {
        this.input = input;
        this.options = options;
        this.startSymbol = startSymbol;
        this.lexer = new Lexer(input, startSymbol == TokenType.START_SERIES_DESCRIPTION, options.unquotedUtf8Names());
    }

    /** Parses a query. Throws {@link ParseException} when it is not valid. */
    public static Expr parse(String query) {
        return parse(query, ParserOptions.DEFAULT);
    }

    public static Expr parse(String query, ParserOptions options) {
        PromqlParser parser = new PromqlParser(query, options, TokenType.START_EXPRESSION);
        return (Expr) parser.run();
    }

    /** Parses a selector such as {@code up{job="api"}} into its matchers. */
    public static List<Matcher> parseSelector(String selector) {
        PromqlParser parser = new PromqlParser(selector, ParserOptions.DEFAULT, TokenType.START_METRIC_SELECTOR);
        VectorSelector parsed = (VectorSelector) parser.run();
        return parsed == null ? List.of() : parsed.matchers;
    }

    public static Labels parseMetric(String metric, ParserOptions options) {
        return (Labels) new PromqlParser(metric, options, TokenType.START_METRIC).run();
    }

    public static SeriesDescription parseSeries(String description, ParserOptions options) {
        return (SeriesDescription) new PromqlParser(description, options, TokenType.START_SERIES_DESCRIPTION).run();
    }

    private Object run() {
        boolean expression = startSymbol == TokenType.START_EXPRESSION;
        try {
            Grammar.run(this);
            if (firstError == null && expression) {
                new Checker(this, lexer).check((Expr) Objects.requireNonNull(result));
            }
        } catch (NullPointerException | ClassCastException | IndexOutOfBoundsException e) {
            // An invalid query left a node without an operand. Prometheus answers with the same text.
            throw new ParseException("unexpected error");
        }
        if (firstError != null) {
            throw firstError;
        }
        return result;
    }

    void error(PositionRange position, String message) {
        if (firstError == null) {
            firstError = new ParseException(position, message, input);
        }
    }

    /** Reports the token the parser stands at. */
    void errorAtToken(String message) {
        error(lookahead.range(), message);
    }

    void unexpected(String context, String expected) {
        if (lookahead.type() == TokenType.ERROR) {
            // The lexer has reported it.
            return;
        }
        errorAtToken("unexpected " + lookahead.describe()
            + (context.isEmpty() ? "" : " in " + context)
            + (expected.isEmpty() ? "" : ", expected " + expected));
    }

    @Override
    public TokenType read(Symbol symbol) {
        if (startSymbol != null) {
            TokenType type = startSymbol;
            startSymbol = null;
            return type;
        }
        if (atEnd) {
            atEnd = false;
            return null;
        }
        do {
            lookahead = lexer.next();
        } while (lookahead.type() == TokenType.COMMENT);
        symbol.item = lookahead;
        switch (lookahead.type()) {
            case ERROR -> {
                error(new PositionRange(lexer.start(), lexer.length()), lookahead.value());
                return null;
            }
            case EOF -> atEnd = true;
            case RIGHT_BRACE, RIGHT_PAREN, RIGHT_BRACKET, DURATION, NUMBER -> lastClosing = lookahead.range().end();
            default -> { }
        }
        return lookahead.type();
    }

    @Override
    public void reduce(int production, Symbol out, Operands in) {
        switch (production) {
            case 1 -> result = in.get(2).value;
            case 3 -> error(PositionRange.ZERO, "no expression found in input");
            case 4, 5 -> result = in.get(2).node;
            case 7 -> unexpected("", "");
            case 23 -> out.node = aggregate(in.get(1).item, (Aggregate) in.get(2).node, args(in.get(3)), false);
            case 24 -> out.node = aggregate(in.get(1).item, (Aggregate) in.get(3).node, args(in.get(2)), false);
            case 25 -> out.node = aggregate(in.get(1).item, new Aggregate(), args(in.get(2)), true);
            case 26 -> {
                unexpected("aggregation", "");
                out.node = aggregate(in.get(1).item, new Aggregate(), List.of(), false);
            }
            case 27, 28 -> {
                Aggregate modifier = new Aggregate();
                modifier.grouping = names(in.get(2));
                modifier.without = production == 28;
                out.node = modifier;
            }
            case 29, 30, 31, 32, 33, 34, 35, 36, 37, 38, 39, 40, 41, 42, 43, 44, 45, 46 ->
                out.node = binary(expr(in.get(1)), in.get(2).item, (Binary) in.get(3).node, expr(in.get(4)));
            case 48, 49 -> {
                Binary modifiers = new Binary();
                modifiers.returnBool = production == 49;
                out.node = modifiers;
            }
            case 50, 51 -> {
                VectorMatching matching = ((Binary) out.node).matching;
                matching.labels = names(in.get(3));
                matching.on = production == 51;
            }
            case 54, 55 -> {
                VectorMatching matching = ((Binary) out.node).matching;
                matching.cardinality = production == 54
                    ? VectorMatching.Cardinality.MANY_TO_ONE : VectorMatching.Cardinality.ONE_TO_MANY;
                matching.include = names(in.get(3));
            }
            case 57 -> fill(out, number(in.get(3)), number(in.get(3)));
            case 58 -> fill(out, number(in.get(3)), null);
            case 59 -> fill(out, null, number(in.get(3)));
            case 60 -> fill(out, number(in.get(3)), number(in.get(5)));
            case 61 -> fill(out, number(in.get(5)), number(in.get(3)));
            case 62, 63 -> out.value = in.get(2).value;
            case 64 -> out.value = new ArrayList<String>();
            case 65 -> {
                unexpected("grouping opts", "\"(\"");
                out.value = null;
            }
            case 66 -> names(out).add(in.get(3).item.value());
            case 67 -> out.value = new ArrayList<>(List.of(in.get(1).item.value()));
            case 68 -> unexpected("grouping opts", "\",\" or \")\"");
            case 69 -> groupingLabel(in.get(1).item, in.get(1).item.value());
            case 70 -> {
                Item quoted = in.get(1).item;
                String label = unquote(quoted.value());
                groupingLabel(quoted, label);
                out.item = new Item(quoted.type(), quoted.position() + 1, label);
            }
            case 71 -> {
                unexpected("grouping opts", "label");
                out.item = Item.NONE;
            }
            case 72 -> out.node = Objects.requireNonNull((NumberLiteral) in.get(2).node);
            case 73 -> out.node = signed(in.get(2).item, (NumberLiteral) in.get(3).node);
            case 74, 75, 76, 77, 78 -> out.node = call(in.get(1).item, args(in.get(2)));
            case 79 -> out.node = in.get(2).node;
            case 80 -> out.node = new ArrayList<Expr>();
            case 81 -> args(out).add(expr(in.get(3)));
            case 82 -> out.node = new ArrayList<>(List.of(expr(in.get(1))));
            case 83 -> error(in.get(2).item.range(), "trailing commas not allowed in function call args");
            case 84 -> out.node = new Paren(expr(in.get(2)), span(in.get(1), in.get(3)));
            case 85 -> {
                if (out.node instanceof NumberLiteral n && n.value <= 0) {
                    error(n.range(), "duration must be greater than 0");
                    out.node = new NumberLiteral(0);
                }
            }
            case 86 -> Modifiers.offset(this, expr(in.get(1)), expr(in.get(3)));
            case 87 -> unexpected("offset", "number, duration, step(), or range()");
            case 88 -> Modifiers.anchored(this, expr(in.get(1)));
            case 89 -> Modifiers.smoothed(this, expr(in.get(1)));
            case 90 -> Modifiers.timestamp(this, expr(in.get(1)), (Double) in.get(3).value);
            case 91 -> Modifiers.startOrEnd(this, expr(in.get(1)), in.get(3).item.type());
            case 92 -> unexpected("@", "timestamp");
            case 95 -> out.node = matrixSelector(expr(in.get(1)), in.get(3).node, span(in.get(2), in.get(4)));
            case 96 -> out.node = subquery(expr(in.get(1)), in.get(3).node, in.get(5).node, in.get(6).item);
            case 97 -> out.node = subquery(expr(in.get(1)), in.get(3).node, null, in.get(5).item);
            case 98 -> unexpected("subquery selector", "\"]\"");
            case 99 -> unexpected("subquery selector", "number, duration, step(), range(), or \"]\"");
            case 100 -> unexpected("subquery or range", "\":\" or \"]\"");
            case 101 -> unexpected("subquery or range selector", "number, duration, step(), or range()");
            case 102 -> out.node = in.get(2).node instanceof NumberLiteral n ? signed(in.get(1).item, n)
                : new Unary(in.get(1).item.type(), expr(in.get(2)), in.get(1).item.position());
            case 103 -> {
                VectorSelector selector = (VectorSelector) in.get(2).node;
                selector.range = PositionRange.of(in.get(1).item.range(), selector.range());
                out.node = named(selector, in.get(1).item.value());
            }
            case 104 -> {
                VectorSelector selector = new VectorSelector();
                selector.range = in.get(1).item.range();
                out.node = named(selector, in.get(1).item.value());
            }
            case 105 -> Objects.requireNonNull((VectorSelector) out.node);
            case 106 -> out.node = selector(matchers(in.get(2)), span(in.get(1), in.get(3)));
            case 107 -> out.node = selector(matchers(in.get(2)), span(in.get(1), in.get(4)));
            case 108 -> out.node = selector(new ArrayList<>(), span(in.get(1), in.get(2)));
            case 109 -> {
                if (out.value != null && in.get(3).value != null) {
                    matchers(out).add((Matcher) in.get(3).value);
                }
            }
            case 110 -> {
                List<Matcher> matchers = new ArrayList<>();
                if (in.get(1).value != null) {
                    matchers.add((Matcher) in.get(1).value);
                }
                out.value = matchers;
            }
            case 111 -> unexpected("label matching", "\",\" or \"}\"");
            case 112, 113 -> out.value = matcher(in.get(1).item, in.get(2).item, in.get(3).item);
            case 114 -> out.value = Matcher.equal(Labels.METRIC_NAME, in.get(1).item.value());
            case 115, 116 -> failed(out, "label matching", "string");
            case 117 -> failed(out, "label matching", "label matching operator");
            case 118 -> failed(out, "label matching", "identifier or \"}\"");
            case 119 -> out.value = new LabelsBuilder((Labels) in.get(2).value)
                .set(Labels.METRIC_NAME, in.get(1).item.value()).build();
            case 154, 155 -> out.value = Labels.of(labels(in.get(2)));
            case 156, 157 -> out.value = Labels.EMPTY;
            case 158 -> labels(out).add((Label) in.get(3).value);
            case 159 -> out.value = new ArrayList<>(List.of((Label) in.get(1).value));
            case 160 -> unexpected("label set", "\",\" or \"}\"");
            case 161, 162 -> out.value = new Label(in.get(1).item.value(), unquote(in.get(3).item.value()));
            case 163 -> out.value = new Label(Labels.METRIC_NAME, in.get(1).item.value());
            case 164, 165 -> failedLabel(out, "string");
            case 166 -> failedLabel(out, "\"=\"");
            case 167 -> failedLabel(out, "identifier or \"}\"");
            case 168 -> result = new SeriesDescription((Labels) in.get(1).value, SeriesParser.values(in.get(2)));
            case 270, 272 -> {
                Item item = in.get(1).item;
                double value = parseNumber(item.value());
                if (production == 270) {
                    out.node = new NumberLiteral(value, false, item.range());
                } else {
                    out.value = value;
                }
            }
            case 271, 273 -> {
                Item item = in.get(1).item;
                double seconds = parseDuration(item);
                if (production == 271) {
                    out.node = new NumberLiteral(seconds, true, item.range());
                } else {
                    out.value = seconds;
                }
            }
            case 274 -> out.value = in.get(2).value;
            case 275 -> out.value = -(Double) in.get(2).value;
            case 281 -> out.node = new StringLiteral(unquote(in.get(1).item.value()), in.get(1).item.range());
            case 282 -> out.item = new Item(TokenType.METRIC_IDENTIFIER, in.get(1).item.position(), unquote(in.get(1).item.value()));
            case 283 -> out.value = null;
            case 285, 297 -> {
                NumberLiteral n = Objects.requireNonNull((NumberLiteral) in.get(1).node);
                out.node = inRange(n, n.range());
            }
            case 286 -> {
                NumberLiteral n = signedValue(in.get(1).item, (NumberLiteral) in.get(2).node);
                NumberLiteral checked = inRange(n, in.get(1).item.range());
                if (checked == n) {
                    startAt(n, in.get(1).item);
                }
                out.node = checked;
            }
            case 287, 305 -> out.node = durationCall(TokenType.STEP, in.get(1), in.get(3));
            case 288, 306 -> out.node = durationCall(TokenType.RANGE, in.get(1), in.get(3));
            case 289, 290 -> out.node = new DurationExpr(in.get(1).item.type(), null,
                durationCall(production == 289 ? TokenType.STEP : TokenType.RANGE, in.get(2), in.get(4)),
                in.get(1).item.position(), 0);
            case 291, 307 -> out.node = new DurationExpr(in.get(1).item.type(), expr(in.get(3)), expr(in.get(5)),
                in.get(1).item.position(), in.get(6).item.range().end());
            case 292 -> {
                int end = in.get(7).item.range().end();
                DurationExpr inner = new DurationExpr(in.get(2).item.type(), expr(in.get(4)), expr(in.get(6)),
                    in.get(2).item.position(), end);
                out.node = new DurationExpr(in.get(1).item.type(), null, inner, in.get(1).item.position(), end);
            }
            case 293 -> out.node = signedDuration(in.get(1).item, in.get(3).node, true);
            case 298 -> out.node = signedDuration(in.get(1).item, in.get(2).node, false);
            case 299 -> out.node = durationMath(TokenType.ADD, in);
            case 300 -> out.node = durationMath(TokenType.SUB, in);
            case 301 -> out.node = durationMath(TokenType.MUL, in);
            case 302 -> out.node = divide(TokenType.DIV, "division by zero", in);
            case 303 -> out.node = divide(TokenType.MOD, "modulo by zero", in);
            case 304 -> out.node = durationMath(TokenType.POW, in);
            case 309 -> out.node = wrap(expr(in.get(2)), span(in.get(1), in.get(3)));
            default -> series.reduce(production, out, in);
        }
    }

    private static Expr expr(Symbol symbol) {
        return Objects.requireNonNull((Expr) symbol.node);
    }

    @SuppressWarnings("unchecked")
    private static List<Expr> args(Symbol symbol) {
        return Objects.requireNonNull((List<Expr>) symbol.node);
    }

    @SuppressWarnings("unchecked")
    private static List<String> names(Symbol symbol) {
        return symbol.value == null ? new ArrayList<>() : (List<String>) symbol.value;
    }

    @SuppressWarnings("unchecked")
    private static List<Matcher> matchers(Symbol symbol) {
        return (List<Matcher>) symbol.value;
    }

    @SuppressWarnings("unchecked")
    private static List<Label> labels(Symbol symbol) {
        return (List<Label>) symbol.value;
    }

    private static Double number(Symbol symbol) {
        return ((NumberLiteral) symbol.node).value;
    }

    private static PositionRange span(Symbol first, Symbol last) {
        return PositionRange.of(first.item.range(), last.item.range());
    }

    private void failed(Symbol out, String context, String expected) {
        unexpected(context, expected);
        out.value = null;
    }

    private void failedLabel(Symbol out, String expected) {
        unexpected("label set", expected);
        out.value = new Label("", "");
    }

    private static void fill(Symbol out, Double left, Double right) {
        VectorMatching matching = ((Binary) out.node).matching;
        matching.fillLeft = left != null ? left : matching.fillLeft;
        matching.fillRight = right != null ? right : matching.fillRight;
    }

    private Binary binary(Expr left, Item op, Binary modifiers, Expr right) {
        modifiers.op = op.type();
        modifiers.left = left;
        modifiers.right = right;
        modifiers.range = PositionRange.of(left.range(), right.range());
        VectorMatching matching = modifiers.matching;
        if (!options.fillModifiers() && (matching.fillLeft != null || matching.fillRight != null)) {
            error(modifiers.range, "binop fill modifiers are experimental and not enabled");
        }
        return modifiers;
    }

    private Aggregate aggregate(Item op, Aggregate modifier, List<Expr> args, boolean overread) {
        modifier.op = op.type();
        int end = overread ? lexer.previousRightParen(lastClosing) : lastClosing;
        modifier.range = new PositionRange(op.position(), end);
        if (args.isEmpty()) {
            error(modifier.range, "no arguments for aggregate expression provided");
            return modifier;
        }
        int wanted = 1;
        if (modifier.op.isAggregatorWithParam()) {
            if (modifier.op.isExperimentalAggregator() && !options.experimentalFunctions()) {
                error(modifier.range, modifier.op
                    + "() is experimental and must be enabled with --enable-feature=promql-experimental-functions");
                return modifier;
            }
            wanted = 2;
            modifier.param = args.get(0);
        }
        if (args.size() != wanted) {
            error(modifier.range, "wrong number of arguments for aggregate expression provided, expected " + wanted
                + ", got " + args.size());
            return modifier;
        }
        modifier.expr = args.get(wanted - 1);
        return modifier;
    }

    private void groupingLabel(Item item, String label) {
        boolean invalid = label.isEmpty() || options.unquotedUtf8Names() && label.indexOf(':') >= 0;
        if (invalid) {
            error(item.range(), "invalid label name for grouping: " + GoStrings.quote(label));
        }
    }

    private Call call(Item name, List<Expr> args) {
        Function function = Function.find(name.value());
        if (function == null) {
            error(name.range(), "unknown function with name " + GoStrings.quote(name.value()));
            function = new Function(name.value(), List.of(), 0, ValueType.NONE, false);
        }
        if (function.experimental() && !options.experimentalFunctions()) {
            error(name.range(), "function " + GoStrings.quote(name.value()) + " is not enabled");
        }
        return new Call(function, args, new PositionRange(name.position(), lastClosing));
    }

    private MatrixSelector matrixSelector(Expr selector, Object range, PositionRange brackets) {
        String message = null;
        if (!(selector instanceof VectorSelector vector)) {
            message = "ranges only allowed for vector selectors";
        } else if (vector.originalOffset != 0 || vector.originalOffsetExpr != null) {
            message = "no offset modifiers allowed before range";
        } else if (vector.timestamp != null || vector.startOrEnd != null) {
            message = "no @ modifiers allowed before range";
        }
        if (message != null) {
            error(brackets, message);
        }
        MatrixSelector matrix = new MatrixSelector();
        matrix.selector = selector;
        matrix.range = nanos(range);
        matrix.rangeExpr = range instanceof DurationExpr d ? d : null;
        matrix.end = lastClosing;
        return matrix;
    }

    private static Subquery subquery(Expr expr, Object range, Object step, Item bracket) {
        Subquery subquery = new Subquery();
        subquery.expr = expr;
        subquery.range = nanos(range);
        subquery.rangeExpr = range instanceof DurationExpr d ? d : null;
        subquery.step = nanos(step);
        subquery.stepExpr = step instanceof DurationExpr d ? d : null;
        subquery.end = bracket.position() + 1;
        return subquery;
    }

    /** A literal number of seconds in nanoseconds, 0 for anything the engine still has to compute. */
    static long nanos(Object node) {
        if (!(node instanceof NumberLiteral n)) {
            return 0;
        }
        double nanos = n.value * 1e9;
        return GoMath.toLong(GoMath.round(nanos));
    }

    private static NumberLiteral signedValue(Item sign, NumberLiteral n) {
        if (sign.type() == TokenType.SUB) {
            n.value *= -1;
        }
        return n;
    }

    private static void startAt(NumberLiteral n, Item sign) {
        n.range = new PositionRange(sign.position(), n.range.end());
    }

    private static NumberLiteral signed(Item sign, NumberLiteral n) {
        signedValue(sign, n);
        startAt(n, sign);
        return n;
    }

    /** The literal, or 0 when it does not fit into a duration. */
    private NumberLiteral inRange(NumberLiteral n, PositionRange position) {
        if (Math.abs(n.value) > 0x1p63 / 1e9) {
            error(position, "duration out of range");
            return new NumberLiteral(0);
        }
        return n;
    }

    private static VectorSelector selector(List<Matcher> matchers, PositionRange range) {
        VectorSelector selector = new VectorSelector();
        selector.matchers = matchers;
        selector.range = range;
        return selector;
    }

    private static VectorSelector named(VectorSelector selector, String name) {
        selector.name = name;
        if (!name.isEmpty()) {
            selector.matchers.add(Matcher.equal(Labels.METRIC_NAME, name));
        }
        return selector;
    }

    private Matcher matcher(Item label, Item operator, Item value) {
        String text = unquote(value.value());
        Matcher.Type type = switch (operator.type()) {
            case EQL -> Matcher.Type.EQUAL;
            case NEQ -> Matcher.Type.NOT_EQUAL;
            case EQL_REGEX -> Matcher.Type.REGEXP;
            case NEQ_REGEX -> Matcher.Type.NOT_REGEXP;
            default -> throw new IllegalStateException("invalid operator");
        };
        try {
            return new Matcher(type, label.value(), text);
        } catch (GoRegex.SyntaxException e) {
            error(PositionRange.of(label.range(), value.range()), e.getMessage());
            return null;
        }
    }

    String unquote(String literal) {
        String text = GoStrings.unquote(literal);
        if (text == null) {
            errorAtToken("error unquoting string " + GoStrings.quote(literal) + ": invalid syntax");
            return "";
        }
        return text;
    }

    double parseNumber(String text) {
        try {
            return GoFloat.parseLiteral(text);
        } catch (NumberFormatException e) {
            errorAtToken("error parsing number: " + e.getMessage());
            return 0;
        }
    }

    private double parseDuration(Item item) {
        try {
            long nanos = GoDuration.parsePrometheus(item.value());
            return nanos / GoDuration.SECOND + nanos % GoDuration.SECOND / 1e9;
        } catch (GoDuration.InvalidException e) {
            error(item.range(), e.getMessage());
            return 0;
        }
    }

    private static DurationExpr durationCall(TokenType op, Symbol name, Symbol paren) {
        return new DurationExpr(op, null, null, name.item.position(), paren.item.range().end());
    }

    private static DurationExpr durationMath(TokenType op, Operands in) {
        return new DurationExpr(op, expr(in.get(1)), expr(in.get(3)), 0, 0);
    }

    private Expr divide(TokenType op, String message, Operands in) {
        if (in.get(3).node instanceof NumberLiteral n && n.value == 0) {
            error(in.get(2).item.range(), message);
            return new NumberLiteral(0);
        }
        return durationMath(op, in);
    }

    private static Expr wrap(Expr expr, PositionRange parens) {
        DurationExpr wrapped = expr instanceof DurationExpr d ? d
            : new DurationExpr(TokenType.ADD, null, expr, parens.start(), parens.end());
        wrapped.wrapped = true;
        return wrapped;
    }

    private Expr signedDuration(Item sign, Object node, boolean parenthesized) {
        if (node instanceof Expr operand && (parenthesized || operand instanceof DurationExpr || operand instanceof NumberLiteral)) {
            Expr expr = parenthesized ? wrap(operand, operand.range()) : operand;
            if (expr instanceof NumberLiteral n) {
                NumberLiteral checked = inRange(signedValue(sign, n), sign.range());
                if (checked == n) {
                    startAt(n, sign);
                }
                return checked;
            }
            return sign.type() == TokenType.SUB ? new DurationExpr(TokenType.SUB, null, expr, sign.position(), 0) : expr;
        }
        error(sign.range(), "expected number literal or duration expression");
        return new NumberLiteral(0);
    }

    int lastClosing() {
        return lastClosing;
    }
}
