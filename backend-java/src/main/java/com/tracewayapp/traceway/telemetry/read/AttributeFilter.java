package com.tracewayapp.traceway.telemetry.read;

/** A condition on one attribute ({@code shared.SessionAttributeFilter}). */
public record AttributeFilter(String key, String value, boolean exclude, boolean contains) {
    /** Matches the attributes column of {@code table} by its JSON entries; the caller skips filters without a key. */
    Sql condition(String table, EmbeddedDialect dialect) {
        String text = dialect.eachText("attr");
        return Sql.of(exclude ? "NOT EXISTS" : "EXISTS")
                .add(" (SELECT 1 FROM json_each(" + table + ".attributes) AS attr WHERE attr.key = ? AND ", key)
                .add(contains ? "instr(lower(" + text + "), lower(?)) > 0)" : text + " = ?)", value);
    }
}
