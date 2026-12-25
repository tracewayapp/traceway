package com.tracewayapp.traceway.query.logql;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/** The values of {@code detected_level}, in the order of their codes. Grafana colours lines by them; it knows critical, not fatal. */
public enum LogLevel {
    UNKNOWN, TRACE, DEBUG, INFO, WARN, ERROR, CRITICAL;

    static final List<String> LABELS = Arrays.stream(values()).map(LogLevel::label).toList();

    /** The code {@link #of} gives a record, in SQL every backend reads. */
    public static final String SQL = """
        CASE
            WHEN UPPER(severity_text) IN ('FATAL', 'CRITICAL') THEN 6
            WHEN UPPER(severity_text) = 'ERROR' THEN 5
            WHEN UPPER(severity_text) IN ('WARN', 'WARNING') THEN 4
            WHEN UPPER(severity_text) = 'INFO' THEN 3
            WHEN UPPER(severity_text) = 'DEBUG' THEN 2
            WHEN UPPER(severity_text) = 'TRACE' THEN 1
            WHEN severity_number >= 21 THEN 6
            WHEN severity_number >= 17 THEN 5
            WHEN severity_number >= 13 THEN 4
            WHEN severity_number >= 9 THEN 3
            WHEN severity_number >= 5 THEN 2
            WHEN severity_number >= 1 THEN 1
            ELSE 0
        END""";

    String label() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** By the severity text when that names a level, otherwise by the OpenTelemetry severity number. */
    static LogLevel of(String severityText, int severityNumber) {
        return switch (severityText.toUpperCase(Locale.ROOT)) {
            case "FATAL", "CRITICAL" -> CRITICAL;
            case "ERROR" -> ERROR;
            case "WARN", "WARNING" -> WARN;
            case "INFO" -> INFO;
            case "DEBUG" -> DEBUG;
            case "TRACE" -> TRACE;
            default -> values()[severityNumber < 1 ? 0 : Math.min(6, (severityNumber - 1) / 4 + 1)];
        };
    }
}
