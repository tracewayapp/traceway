package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.models.telemetry.search.AttributeFilter;
import com.tracewayapp.traceway.models.telemetry.search.NameFilter;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import java.util.Locale;

/** The conditions of the filters a list is narrowed by. */
final class Conditions {
    private Conditions() {}

    /** What a name filter adds to a {@code WHERE}, with {@code prefix} in front of the columns. */
    static Sql name(NameFilter filter, String prefix, String nameColumn) {
        String name = prefix + nameColumn;
        String rootColumn = prefix + "is_root";
        String methodPrefix = filter.method().toUpperCase(Locale.ROOT) + " ";
        return Sql.of("")
                .addIf(!filter.search().isEmpty(), " AND INSTR(LOWER(" + name + "), LOWER(?)) > 0", filter.search())
                .addIf(filter.root().equals("root"), " AND " + rootColumn + " = 1")
                .addIf(filter.root().equals("non_root"), " AND " + rootColumn + " = 0")
                // SUBSTR rather than LIKE keeps % and _ in the value literal.
                .addIf(!filter.method().isEmpty(), " AND UPPER(SUBSTR(" + name + ", 1, " + methodPrefix.length() + ")) = ?",
                        methodPrefix);
    }

    /** Matches the attributes column of {@code table} by its JSON entries; the caller skips filters without a key. */
    static Sql attribute(AttributeFilter filter, String table, EmbeddedDialect dialect) {
        String text = dialect.eachText("attr");
        return Sql.of(filter.exclude() ? "NOT EXISTS" : "EXISTS")
                .add(" (SELECT 1 FROM json_each(" + table + ".attributes) AS attr WHERE attr.key = ? AND ", filter.key())
                .add(filter.contains() ? "instr(lower(" + text + "), lower(?)) > 0)" : text + " = ?)", filter.value());
    }
}
