package com.tracewayapp.traceway.queries.logquery;

import com.tracewayapp.traceway.queries.QueryError;
import com.tracewayapp.traceway.queries.promql.labels.Matcher;
import com.tracewayapp.traceway.queries.text.RegexValues;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * The part of a log expression SQL can apply: its matchers, and the filters of its pipeline up to the first stage that
 * changes what they would see. SQL may keep lines the expression drops, never the other way around.
 */
final class QueryPlan {
    /** The longest range whose lines may all be searched for a text. */
    private static final Duration MAX_UNSCOPED_SEARCH = Duration.ofHours(24);

    private final List<LogCondition> conditions = new ArrayList<>();
    private final List<String> contains = new ArrayList<>();
    private final List<String> excludes = new ArrayList<>();
    private final boolean searchesLines;
    /** SQL keeps exactly the lines the expression keeps, with their text and labels unchanged, so it can also count and limit them. */
    private boolean exact;

    private QueryPlan(boolean exact, boolean searchesLines) {
        this.exact = exact;
        this.searchesLines = searchesLines;
    }

    static QueryPlan of(LogExpr expr) {
        QueryPlan plan = new QueryPlan(expr.unwrap() == null, expr.searchesLines());
        for (Matcher matcher : expr.matchers()) {
            plan.addOr(condition(matcher));
        }
        boolean lineChanged = false;
        boolean labelsChanged = false;
        boolean mayFail = false;
        for (Stage stage : expr.stages()) {
            switch (stage) {
                case LineFilter filter -> plan.addLineFilter(filter, lineChanged);
                case LabelFilter filter -> {
                    List<LogCondition> filters = labelsChanged ? null : conditions(filter, mayFail);
                    if (filters == null) {
                        plan.exact = false;
                    } else {
                        plan.conditions.addAll(filters);
                    }
                    // A number, duration or size that does not convert sets __error__.
                    mayFail |= filter.comparesNumbers();
                }
                case DropLabels drop when drop.items().stream().allMatch(item -> isError(item.name())) -> { }
                case DropLabels _ -> {
                    labelsChanged = true;
                    plan.exact = false;
                }
                case Decolorize _, LineFormat _ -> {
                    lineChanged = true;
                    mayFail = true;
                    plan.exact = false;
                }
                default -> {
                    lineChanged |= stage instanceof UnpackParser;
                    labelsChanged = true;
                    mayFail = true;
                    plan.exact = false;
                }
            }
        }
        return plan;
    }

    boolean isExact() {
        return exact;
    }

    void requireLineCheck() {
        exact = false;
    }

    void add(LogCondition condition) {
        conditions.add(condition);
    }

    private void addOr(LogCondition condition) {
        if (condition == null) {
            exact = false;
        } else {
            conditions.add(condition);
        }
    }

    private void addLineFilter(LineFilter filter, boolean lineChanged) {
        if (lineChanged) {
            exact = false;
        } else if (filter.operator().equals("|=") && filter.values().size() == 1) {
            contains.add(filter.values().getFirst());
        } else if (filter.operator().equals("!=")) {
            excludes.addAll(filter.values());
        } else {
            exact = false;
        }
    }

    LogFilter filter(UUID projectId, Instant after, Instant until) {
        return new LogFilter(projectId, after, until, conditions, List.of(), contains, excludes);
    }

    List<LogCondition> conditions() {
        return conditions;
    }

    /**
     * Refuses a search for text over a long range that nothing narrows. A selector such as {@code service_name=~".+"} still
     * reads every line, so it takes a positive condition SQL can apply.
     */
    void requireNarrowSearch(Duration range) {
        if (!searchesLines || range.compareTo(MAX_UNSCOPED_SEARCH) <= 0) {
            return;
        }
        for (LogCondition condition : conditions) {
            boolean isAnyLevel = condition.field().kind() == LogField.Kind.LEVEL && condition.values().size() == LogLevel.LABELS.size();
            if (!condition.negated() && !condition.values().contains("") && !isAnyLevel) {
                return;
            }
        }
        throw QueryError.execution("body search over more than 24 hours requires a specific service, level or attribute filter;"
            + " narrow the range or add a filter such as service_name=\"api\"");
    }

    /** The condition that is exactly this matcher, null when SQL has none. */
    private static LogCondition condition(Matcher matcher) {
        LogField field = LogField.of(matcher.name());
        if (field == null) {
            return null;
        }
        if (field.kind() == LogField.Kind.LEVEL) {
            // A line always has one of a few levels, so any matcher is a list of them.
            return new LogCondition(field, LogLevel.LABELS.stream().filter(matcher::matches).toList(), false);
        }
        return switch (matcher.type()) {
            case EQUAL -> new LogCondition(field, List.of(matcher.value()), false);
            case NOT_EQUAL -> new LogCondition(field, List.of(matcher.value()), true);
            case REGEXP, NOT_REGEXP -> {
                List<String> values = RegexValues.of(matcher.value());
                yield values == null ? null : new LogCondition(field, values, matcher.type() == Matcher.Type.NOT_REGEXP);
            }
        };
    }

    /** The conditions of text comparisons joined with and, null for any other filter. */
    private static List<LogCondition> conditions(LabelFilter filter, boolean mayFail) {
        return switch (filter) {
            case LabelFilter.And and -> {
                List<LogCondition> left = conditions(and.left(), mayFail);
                List<LogCondition> right = conditions(and.right(), mayFail);
                if (left == null || right == null) {
                    yield null;
                }
                List<LogCondition> both = new ArrayList<>(left);
                both.addAll(right);
                yield both;
            }
            case LabelFilter.Text(Matcher matcher) when isError(matcher.name()) && !mayFail ->
                // Nothing can have set it yet, so the filter holds for every line or for none.
                matcher.matches("") ? List.of() : List.of(new LogCondition(LogField.LEVEL, List.of(), false));
            case LabelFilter.Text(Matcher matcher) -> {
                LogCondition condition = condition(matcher);
                yield condition == null ? null : List.of(condition);
            }
            case LabelFilter.Or _, LabelFilter.Number _ -> null;
        };
    }

    private static boolean isError(String label) {
        return label.equals(LineLabels.ERROR) || label.equals(LineLabels.ERROR_DETAILS);
    }
}
