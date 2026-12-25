package com.tracewayapp.traceway.query.logql;

/** A parsed log query, which returns lines. */
public record LoggedLines(LogExpr expr) implements LogqlQuery {}
