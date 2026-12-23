package com.tracewayapp.traceway.queries.promql.parser;

/**
 * The tokens of PromQL, in the order the grammar tables number them. The {@code _START} and {@code _END} entries only
 * mark the ranges the grammar groups tokens in.
 */
public enum TokenType {
    EQL("="),
    BLANK("_"),
    COLON(":"),
    COMMA(","),
    COMMENT,
    DURATION,
    EOF,
    ERROR,
    IDENTIFIER,
    LEFT_BRACE("{"),
    LEFT_BRACKET("["),
    LEFT_PAREN("("),
    OPEN_HIST("{{"),
    CLOSE_HIST("}}"),
    METRIC_IDENTIFIER,
    NUMBER,
    RIGHT_BRACE("}"),
    RIGHT_BRACKET("]"),
    RIGHT_PAREN(")"),
    SEMICOLON(";"),
    SPACE("<space>"),
    STRING,
    TIMES("x"),
    HISTOGRAM_DESC_START,
    SUM_DESC,
    COUNT_DESC,
    SCHEMA_DESC,
    OFFSET_DESC,
    NEGATIVE_OFFSET_DESC,
    BUCKETS_DESC,
    NEGATIVE_BUCKETS_DESC,
    ZERO_BUCKET_DESC,
    ZERO_BUCKET_WIDTH_DESC,
    CUSTOM_VALUES_DESC,
    COUNTER_RESET_HINT_DESC,
    HISTOGRAM_DESC_END,
    OPERATORS_START,
    ADD("+"),
    DIV("/"),
    EQLC("=="),
    EQL_REGEX("=~"),
    GTE(">="),
    GTR(">"),
    TRIM_UPPER("</"),
    TRIM_LOWER(">/"),
    LAND("and"),
    LOR("or"),
    LSS("<"),
    LTE("<="),
    LUNLESS("unless"),
    MOD("%"),
    MUL("*"),
    NEQ("!="),
    NEQ_REGEX("!~"),
    POW("^"),
    SUB("-"),
    AT("@"),
    ATAN2("atan2"),
    OPERATORS_END,
    AGGREGATORS_START,
    AVG("avg"),
    BOTTOMK("bottomk"),
    COUNT("count"),
    COUNT_VALUES("count_values"),
    GROUP("group"),
    MAX("max"),
    MIN("min"),
    QUANTILE("quantile"),
    STDDEV("stddev"),
    STDVAR("stdvar"),
    SUM("sum"),
    TOPK("topk"),
    LIMITK("limitk"),
    LIMIT_RATIO("limit_ratio"),
    AGGREGATORS_END,
    KEYWORDS_START,
    BOOL("bool"),
    BY("by"),
    GROUP_LEFT("group_left"),
    GROUP_RIGHT("group_right"),
    FILL("fill"),
    FILL_LEFT("fill_left"),
    FILL_RIGHT("fill_right"),
    IGNORING("ignoring"),
    OFFSET("offset"),
    SMOOTHED("smoothed"),
    ANCHORED("anchored"),
    ON("on"),
    WITHOUT("without"),
    KEYWORDS_END,
    PREPROCESSOR_START,
    START("start"),
    END("end"),
    STEP("step"),
    RANGE("range"),
    MAX_OF("max_of"),
    MIN_OF("min_of"),
    PREPROCESSOR_END,
    COUNTER_RESET_HINTS_START,
    UNKNOWN_COUNTER_RESET,
    COUNTER_RESET,
    NOT_COUNTER_RESET,
    GAUGE_TYPE,
    COUNTER_RESET_HINTS_END,
    START_SYMBOLS_START,
    START_METRIC,
    START_SERIES_DESCRIPTION,
    START_EXPRESSION,
    START_METRIC_SELECTOR,
    START_SYMBOLS_END;

    private final String text;

    TokenType() {
        this(null);
    }

    TokenType(String text) {
        this.text = text;
    }

    /** How the token is written, null for tokens with a value of their own. */
    public String text() {
        return text;
    }

    public boolean isOperator() {
        return between(OPERATORS_START, OPERATORS_END);
    }

    public boolean isAggregator() {
        return between(AGGREGATORS_START, AGGREGATORS_END);
    }

    public boolean isKeyword() {
        return between(KEYWORDS_START, KEYWORDS_END);
    }

    public boolean isAggregatorWithParam() {
        return switch (this) {
            case TOPK, BOTTOMK, COUNT_VALUES, QUANTILE, LIMITK, LIMIT_RATIO -> true;
            default -> false;
        };
    }

    public boolean isExperimentalAggregator() {
        return this == LIMITK || this == LIMIT_RATIO;
    }

    public boolean isComparison() {
        return switch (this) {
            case EQLC, NEQ, LTE, LSS, GTE, GTR -> true;
            default -> false;
        };
    }

    public boolean isSetOperator() {
        return this == LAND || this == LOR || this == LUNLESS;
    }

    private boolean between(TokenType start, TokenType end) {
        return ordinal() > start.ordinal() && ordinal() < end.ordinal();
    }

    @Override
    public String toString() {
        return text != null ? text : "<Item " + (ordinal() + 57346) + ">";
    }
}
