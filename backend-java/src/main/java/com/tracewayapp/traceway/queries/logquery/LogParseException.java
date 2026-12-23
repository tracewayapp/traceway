package com.tracewayapp.traceway.queries.logquery;

import com.tracewayapp.traceway.queries.text.GoStrings;

/** A query that is not LogQL. */
final class LogParseException extends RuntimeException {
    LogParseException(String message) {
        super(message, null, false, false);
    }

    /** @param at the index in the query; the message counts bytes from 1 */
    LogParseException(String query, int at, String message) {
        this("parse error at position " + (GoStrings.utf8Length(query.substring(0, at)) + 1) + ": " + message);
    }
}
