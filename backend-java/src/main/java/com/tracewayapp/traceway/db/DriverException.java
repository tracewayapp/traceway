package com.tracewayapp.traceway.db;

import java.sql.SQLException;

/** A driver's error in the words of the Go server's driver, which reach responses, logs and stored incidents. */
public final class DriverException extends SQLException {
    DriverException(String message, SQLException cause) {
        super(message, cause.getSQLState(), cause.getErrorCode(), cause);
    }

    /** Spring puts a cause's {@code toString()} in its own message, so the class name must not be in it. */
    @Override
    public String toString() {
        return getMessage();
    }
}
