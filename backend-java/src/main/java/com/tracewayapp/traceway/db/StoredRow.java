package com.tracewayapp.traceway.db;

import java.sql.SQLException;
import java.util.UUID;

/** A result row of any of the telemetry stores, for the reads that are one for all of them. */
public interface StoredRow {
    String text(String column) throws SQLException;

    long number(String column) throws SQLException;

    double decimal(String column) throws SQLException;

    UUID uuid(String column) throws SQLException;
}
