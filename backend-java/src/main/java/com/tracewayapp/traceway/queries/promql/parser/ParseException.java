package com.tracewayapp.traceway.queries.promql.parser;

/** A query that is not valid PromQL. The message is the first problem with its position, as Prometheus reports it. */
public final class ParseException extends RuntimeException {
    private final PositionRange position;
    private final String detail;

    ParseException(PositionRange position, String detail, String query) {
        super(position.startIn(query) + ": parse error: " + detail, null, false, false);
        this.position = position;
        this.detail = detail;
    }

    /** A query the parser could not make sense of at all. */
    ParseException(String message) {
        super(message, null, false, false);
        this.position = PositionRange.NONE;
        this.detail = message;
    }

    public PositionRange position() {
        return position;
    }

    /** The message without the position. */
    public String detail() {
        return detail;
    }
}
