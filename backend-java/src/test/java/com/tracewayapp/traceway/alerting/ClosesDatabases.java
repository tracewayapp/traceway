package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.db.Db;
import java.util.Arrays;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

/** Closes a {@link TestServer}'s databases before JUnit deletes their directory: an open pool can still write a file there. */
public final class ClosesDatabases implements AfterEachCallback {
    @Override
    public void afterEach(ExtensionContext context) throws Exception {
        for (Database database : Arrays.asList(Db.main(), Db.telemetry())) {
            // Null while no test has opened a database yet.
            if (database != null && database.dataSource() instanceof AutoCloseable pool) {
                pool.close();
            }
        }
    }
}
