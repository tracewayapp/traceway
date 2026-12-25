package com.tracewayapp.traceway.query.promql.parser;

import com.tracewayapp.traceway.query.text.ByteText;

/** A token of a query. The type is null for the item of a failed production. */
record Item(TokenType type, int position, String value) {
    static final Item NONE = new Item(null, 0, "");

    PositionRange range() {
        return new PositionRange(position, position + ByteText.utf8Length(value));
    }

    /** The token in an error message, such as {@code number "12"} or {@code <op:+>}. */
    String describe() {
        if (type == null) {
            return "\"<Item 0>\" " + this;
        }
        if (type.text() != null) {
            return toString();
        }
        String kind = switch (type) {
            case ERROR -> "error";
            case EOF -> "end of input";
            case COMMENT -> "comment";
            case IDENTIFIER -> "identifier";
            case METRIC_IDENTIFIER -> "metric identifier";
            case STRING -> "string";
            case NUMBER -> "number";
            case DURATION -> "duration";
            default -> ByteText.quote(type.toString());
        };
        return type == TokenType.EOF ? kind : kind + " " + this;
    }

    @Override
    public String toString() {
        if (type == TokenType.EOF) {
            return "EOF";
        }
        if (type == TokenType.ERROR) {
            return value;
        }
        if (type == TokenType.IDENTIFIER || type == TokenType.METRIC_IDENTIFIER) {
            return ByteText.quote(value);
        }
        if (type != null && type.isKeyword()) {
            return "<" + value + ">";
        }
        if (type != null && type.isOperator()) {
            return "<op:" + value + ">";
        }
        if (type != null && type.isAggregator()) {
            return "<aggr:" + value + ">";
        }
        if (ByteText.utf8Length(value) > 10) {
            int end = value.offsetByCodePoints(0, Math.min(10, value.codePointCount(0, value.length())));
            return ByteText.quote(value.substring(0, end)) + "...";
        }
        return ByteText.quote(value);
    }
}
