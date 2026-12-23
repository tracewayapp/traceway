package com.tracewayapp.traceway.queries.logquery;

/** A parsed log query, which returns lines. */
public record LoggedLines(LogExpr expr) implements LogqlQuery {}
