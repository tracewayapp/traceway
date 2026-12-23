package com.tracewayapp.traceway.telemetry.read;

import java.util.Locale;

/** What narrows a grouped list: a substring of the name, root spans or not, and an HTTP method. Empty means all. */
public record NameFilter(String search, String root, String method) {
    public static final NameFilter NONE = new NameFilter("", "", "");

    /** Conditions to add to a {@code WHERE}, with {@code prefix} in front of the columns. */
    Sql and(String prefix, String nameColumn) {
        String name = prefix + nameColumn;
        String rootColumn = prefix + "is_root";
        String methodPrefix = method.toUpperCase(Locale.ROOT) + " ";
        return Sql.of("")
                .addIf(!search.isEmpty(), " AND INSTR(LOWER(" + name + "), LOWER(?)) > 0", search)
                .addIf(root.equals("root"), " AND " + rootColumn + " = 1")
                .addIf(root.equals("non_root"), " AND " + rootColumn + " = 0")
                // SUBSTR rather than LIKE keeps % and _ in the value literal.
                .addIf(!method.isEmpty(), " AND UPPER(SUBSTR(" + name + ", 1, " + methodPrefix.length() + ")) = ?", methodPrefix);
    }
}
