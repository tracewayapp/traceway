package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.search.FieldCondition;

/** The SQL of conditions on built-in fields. */
public final class FieldConditions {
    private FieldConditions() {}

    /** @param contains tests the column for a part of its text, in any case, with the part as its placeholder */
    public static Sql of(FieldCondition<?> condition, String contains) {
        return of(condition, Sql.of(condition.operator().isSubstring() ? contains : condition.field().column() + " = ?",
                condition.value()));
    }

    /** @param test holds for the rows the condition is about, whether it keeps them or leaves them out */
    public static Sql of(FieldCondition<?> condition, Sql test) {
        return condition.operator().excludes() ? Sql.of("NOT (").add(test).add(")") : test;
    }
}
