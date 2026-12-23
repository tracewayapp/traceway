package com.tracewayapp.traceway.queries.logquery;

/** The lines to read. @param limit stops the read after that many, zero reads them all */
public record LogSelect(LogFilter filter, Order order, int limit) {
    public enum Order { NONE, OLDEST_FIRST, NEWEST_FIRST }
}
