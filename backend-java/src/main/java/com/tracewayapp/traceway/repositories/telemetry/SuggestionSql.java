package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.search.FilterSuggestion;
import java.util.List;

/**
 * The query for suggestions; the stores differ in how they take a column of attributes apart. Keys only ever reach the SQL as
 * values, so that dots, quotes and brackets in them never become part of a JSON path.
 */
public interface SuggestionSql {
    /** The keys of a column, with the prefix in front, as {@code candidate}. */
    Sql attributeKeys(SuggestionSource.Attributes attributes, Sql from);

    /** The values under a key of a column, as {@code candidate}. */
    Sql attributeValues(SuggestionSource.Attributes attributes, String key, Sql from);

    /** Tests a text for a part of it, in any case, with the part as the placeholder. */
    String textContains(String text);

    /**
     * What to offer, as the column {@code candidate}. A search puts the shortest first, so that the value which is exactly what
     * was typed is never among those the limit cuts off.
     *
     * @param from the rows of the list: a table with its conditions
     * @throws UnknownSuggestionException when the rows have no such field or key
     */
    default Sql suggestions(FilterSuggestion wanted, SuggestionSource source, Sql from) {
        Sql candidates = Sql.of("SELECT candidate FROM (").add(wanted.field().isEmpty() ? ofAttributes(wanted.key(), source, from)
                : ofField(wanted, source, from));
        return candidates.add(") candidates WHERE length(candidate) BETWEEN 1 AND 256")
                .addIf(!wanted.search().isEmpty(), " AND " + textContains("candidate"), wanted.search())
                .add(" GROUP BY candidate ORDER BY " + (wanted.search().isEmpty() ? "" : "length(candidate), ")
                        + "candidate LIMIT 40");
    }

    private static Sql ofField(FilterSuggestion wanted, SuggestionSource source, Sql from) {
        String column = source.columns().get(wanted.field());
        if (column == null || !wanted.key().isEmpty()) {
            throw new UnknownSuggestionException();
        }
        return Sql.of("SELECT " + column + " AS candidate FROM ").add(from);
    }

    private Sql ofAttributes(String key, SuggestionSource source, Sql from) {
        List<Sql> parts = key.isEmpty() ? source.attributes().stream().map(column -> attributeKeys(column, from)).toList()
                : source.attributes().stream()
                        .filter(column -> key.startsWith(column.prefix()) && key.length() > column.prefix().length())
                        .map(column -> attributeValues(column, key.substring(column.prefix().length()), from)).toList();
        if (parts.isEmpty()) {
            throw new UnknownSuggestionException();
        }
        Sql all = Sql.of("");
        for (Sql part : parts) {
            all.add(all.text().isEmpty() ? "" : " UNION ALL ").add(part);
        }
        return all;
    }
}
