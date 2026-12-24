package com.tracewayapp.traceway.db.clickhouse;

import com.tracewayapp.traceway.util.GoFloat;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * Puts values into the {@code ?} placeholders of a statement as clickhouse-go does: as literals in the text. A time is
 * written in whole seconds there, which decides what a comparison with a finer column matches, so it is here too; a query
 * that needs more precision writes it out itself.
 */
public final class Literals {
    private static final DateTimeFormatter SECONDS = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC);

    private Literals() {}

    /** {@code \?} stands for a question mark that is no placeholder. */
    public static String bind(String sql, List<Object> args) {
        StringBuilder bound = new StringBuilder(sql.length() + args.size() * 24);
        int next = 0;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (c == '\\' && i + 1 < sql.length() && sql.charAt(i + 1) == '?') {
                bound.append('?');
                i++;
            } else if (c != '?') {
                bound.append(c);
            } else if (next < args.size()) {
                append(bound, args.get(next++));
            } else {
                throw new IllegalArgumentException("have no arg for a ? of: " + sql);
            }
        }
        if (next < args.size()) {
            throw new IllegalArgumentException(args.size() + " args for " + next + " placeholders of: " + sql);
        }
        return bound.toString();
    }

    public static String quote(String text) {
        StringBuilder quoted = new StringBuilder(text.length() + 2);
        append(quoted, text);
        return quoted.toString();
    }

    private static void append(StringBuilder out, Object value) {
        switch (value) {
            case null -> out.append("NULL");
            case String text -> {
                out.append('\'');
                for (int i = 0; i < text.length(); i++) {
                    char c = text.charAt(i);
                    if (c == '\\' || c == '\'') {
                        out.append('\\');
                    }
                    out.append(c);
                }
                out.append('\'');
            }
            case UUID id -> out.append('\'').append(id).append('\'');
            case Instant time -> out.append("toDateTime('").append(SECONDS.format(time)).append("', 'UTC')");
            case Boolean flag -> out.append(flag ? '1' : '0');
            case Double number -> out.append(GoFloat.formatG(number));
            case Collection<?> values -> {
                out.append('[');
                String separator = "";
                for (Object item : values) {
                    out.append(separator);
                    append(out, item);
                    separator = ", ";
                }
                out.append(']');
            }
            default -> out.append(value);
        }
    }
}
