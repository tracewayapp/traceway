package com.tracewayapp.traceway.db;

import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCreator;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.core.SqlProvider;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Sends a read again, on another connection, when it finds its own dead. Nobody notices that way that the server or something in
 * front of it dropped the connection. Within a transaction the statements before it are lost as well, so that fails.
 */
final class RepeatedReads extends JdbcTemplate {
    private final DataSource dataSource;

    RepeatedReads(DataSource dataSource) {
        this.dataSource = dataSource;
        setDataSource(dataSource);
    }

    /** All queries come through here. */
    @Override
    public <T> @Nullable T query(PreparedStatementCreator statement, @Nullable PreparedStatementSetter values,
            ResultSetExtractor<T> rows) {
        try {
            return super.query(statement, values, rows);
        } catch (DatabaseException e) {
            if (!e.isConnectionDead() || !isRead(statement) || TransactionSynchronizationManager.hasResource(dataSource)) {
                throw e;
            }
            return super.query(statement, values, rows);
        }
    }

    private static boolean isRead(PreparedStatementCreator statement) {
        return statement instanceof SqlProvider text && text.getSql() != null
                && text.getSql().stripLeading().regionMatches(true, 0, "SELECT", 0, 6);
    }
}
