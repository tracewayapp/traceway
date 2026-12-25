package com.tracewayapp.traceway.query.logql;

import com.tracewayapp.traceway.repositories.telemetry.sql.SqlRead;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

/**
 * What a query hands to SQL: the project, a time range open at {@code after} and closed at {@code until}, and conditions
 * every line has to meet. The query checks each line itself, so more lines may be read than it wants, never fewer.
 *
 * @param alternatives groups of conditions, of which a line has to meet one unless there are none
 * @param contains texts in the line, matching case, and {@code excludes} those that are not
 */
public record LogFilter(
    UUID projectId, Instant after, Instant until, List<LogCondition> conditions, List<List<LogCondition>> alternatives,
    List<String> contains, List<String> excludes
) {
    /**
     * Adds everything but the project and the time range.
     *
     * @param field the expression of a field; {@code position} finds a text, its placeholder, in the line
     */
    public void where(SqlRead read, Function<LogField, String> field, String position) {
        if (!conditions.isEmpty()) {
            read.add(" AND ");
            all(read, conditions, field);
        }
        for (int i = 0; i < alternatives.size(); i++) {
            read.add(i == 0 ? " AND (" : " OR ");
            all(read, alternatives.get(i), field);
        }
        if (!alternatives.isEmpty()) {
            read.add(")");
        }
        for (String text : contains) {
            read.add(" AND " + position + " > 0", text);
        }
        for (String text : excludes) {
            read.add(" AND " + position + " = 0", text);
        }
    }

    private static void all(SqlRead read, List<LogCondition> conditions, Function<LogField, String> field) {
        String separator = "";
        for (LogCondition condition : conditions) {
            List<Object> values = condition.stored();
            if (!values.isEmpty()) {
                read.add(separator + field.apply(condition.field()) + (condition.negated() ? " NOT IN (" : " IN ("));
                read.list(values).add(")");
            } else if (!condition.negated()) {
                read.add(separator + "1 = 0");
            } else {
                continue;
            }
            separator = " AND ";
        }
        if (separator.isEmpty()) {
            read.add("1 = 1");
        }
    }
}
