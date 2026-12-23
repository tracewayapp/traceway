package com.tracewayapp.traceway.queries.logquery;

/**
 * What one query may read and hold.
 *
 * @param lines read from storage
 * @param series a range aggregation produces before the query around it aggregates them
 * @param countRows past which lines are read one by one, as SQL would hold too many groups
 * @param points all range aggregations of a query produce
 * @param resultBytes of formatted lines, or of the labels of metric series
 * @param countsInSql whether a sum of counted lines may be counted by the database
 */
record LogLimits(int lines, int series, int countRows, int points, int resultBytes, boolean countsInSql) {
    static final LogLimits DEFAULT = new LogLimits(5_000_000, 50_000, 100_000, 10_000_000, 32 << 20, true);
}
