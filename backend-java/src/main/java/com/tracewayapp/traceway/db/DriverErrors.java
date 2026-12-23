package com.tracewayapp.traceway.db;

import org.postgresql.util.PSQLException;
import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;

import java.sql.SQLException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Rewords driver errors as modernc.org/sqlite, lib/pq and clickhouse-go word them. */
final class DriverErrors {
    private static final Pattern CLICKHOUSE = Pattern.compile(
            "^Code: \\d+\\. (?:DB::Exception: )?(.*?)\\.?(?: \\([A-Z][A-Z0-9_]*\\))?(?: \\(version [^)]*\\)+)?$", Pattern.DOTALL);

    private DriverErrors() {}

    static SQLException translate(SQLException error) {
        return switch (error) {
            case DriverException done -> done;
            case SQLiteException sqlite -> new DriverException(sqliteMessage(sqlite), sqlite);
            case PSQLException pg when pg.getServerErrorMessage() != null ->
                    new DriverException("pq: " + pg.getServerErrorMessage().getMessage(), pg);
            default -> error;
        };
    }

    private static String sqliteMessage(SQLiteException error) {
        SQLiteErrorCode code = error.getResultCode();
        String text = error.getMessage();
        String prefix = code + " (";
        String detail = text.startsWith(prefix) && text.endsWith(")")
                ? text.substring(prefix.length(), text.length() - 1) : text;
        String kind = sqliteKind(code.code);
        String suffix = " (" + code.code + ")" + (code == SQLiteErrorCode.SQLITE_BUSY ? " (SQLITE_BUSY)" : "");
        return detail.equals(kind) ? kind + suffix : kind + ": " + detail + suffix;
    }

    /** {@code sqlite3_errstr}. */
    private static String sqliteKind(int code) {
        if (code == 516) {
            return "abort due to ROLLBACK";
        }
        return switch (code & 0xff) {
            case 1 -> "SQL logic error";
            case 3 -> "access permission denied";
            case 4 -> "query aborted";
            case 5 -> "database is locked";
            case 6 -> "database table is locked";
            case 7 -> "out of memory";
            case 8 -> "attempt to write a readonly database";
            case 9 -> "interrupted";
            case 10 -> "disk I/O error";
            case 11 -> "database disk image is malformed";
            case 12 -> "unknown operation";
            case 13 -> "database or disk is full";
            case 14 -> "unable to open database file";
            case 15 -> "locking protocol";
            case 17 -> "database schema has changed";
            case 18 -> "string or blob too big";
            case 19 -> "constraint failed";
            case 20 -> "datatype mismatch";
            case 21 -> "bad parameter or other API misuse";
            case 23 -> "authorization denied";
            case 25 -> "column index out of range";
            case 26 -> "file is not a database";
            case 27 -> "notification message";
            case 28 -> "warning message";
            default -> "unknown error";
        };
    }

    /** The body of a failed ClickHouse HTTP answer as clickhouse-go's {@code Exception.Error()}. */
    static String clickHouse(Integer code, String body) {
        Matcher m = CLICKHOUSE.matcher(body);
        if (code == null || !m.matches()) {
            return body;
        }
        return "code: " + code + ", message: " + m.group(1);
    }
}
