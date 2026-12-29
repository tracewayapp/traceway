package com.tracewayapp.traceway.db;

import java.sql.SQLException;
import javax.sql.DataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;

/** Spring's transactions on one database, followed by the work that was left for {@link AfterCommit}. */
final class TransactionManager extends DataSourceTransactionManager {
    TransactionManager(DataSource dataSource) {
        super(dataSource);
    }

    @Override
    protected void doBegin(Object transaction, TransactionDefinition definition) {
        PostgresConnections.forTransaction(() -> super.doBegin(transaction, definition));
    }

    @Override
    protected RuntimeException translateException(String task, SQLException error) {
        return DatabaseException.of(error);
    }

    @Override
    protected void doCleanupAfterCompletion(Object transaction) {
        super.doCleanupAfterCompletion(transaction);
        AfterCommit.runDue();
    }
}
