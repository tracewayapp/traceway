package com.tracewayapp.traceway.db;

import java.sql.SQLException;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;

/**
 * A statement the database refused. The message is the database's own: the statement stays out of it, because messages reach
 * answers and the monitoring project.
 */
public final class DatabaseException extends DataAccessException {
    private static final String UNIQUE_VIOLATION = "23505";

    private DatabaseException(SQLException cause) {
        super(cause.getMessage(), cause);
    }

    static DataAccessException of(SQLException error) {
        return violatesUnique(error) ? new DuplicateKeyException(error.getMessage(), error) : new DatabaseException(error);
    }

    private static boolean violatesUnique(SQLException error) {
        return UNIQUE_VIOLATION.equals(error.getSQLState())
                || error.getMessage() != null && error.getMessage().contains("UNIQUE constraint failed");
    }
}
