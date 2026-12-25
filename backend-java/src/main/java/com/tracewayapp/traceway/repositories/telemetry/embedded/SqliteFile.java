package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.EmbeddedStorage;
import com.tracewayapp.traceway.db.Db;
import java.sql.Statement;
import org.springframework.stereotype.Repository;

/** The pages of the telemetry file. */
@Repository
@EmbeddedStorage
public class SqliteFile {
    private final Db db;
    private final EmbeddedInserts embeddedInserts;

    SqliteFile(Db db, EmbeddedInserts embeddedInserts) {
        this.db = db;
        this.embeddedInserts = embeddedInserts;
    }

    /**
     * Moves up to so many unused pages out of the file, which shrinks at the next checkpoint. Returns how many it moved: none in a
     * file that was created without auto-vacuum.
     */
    public int freePages(int most) {
        return embeddedInserts.inTurn(() -> {
            int before = unusedPages();
            db.telemetry().onConnection(connection -> {
                // It frees one page per step, and the driver steps only an update without parameters to its end.
                try (Statement statement = connection.createStatement()) {
                    return statement.executeUpdate("PRAGMA incremental_vacuum(" + most + ")");
                }
            });
            return before - unusedPages();
        });
    }

    private int unusedPages() {
        return db.telemetry().jdbc().sql("PRAGMA freelist_count").query(Integer.class).single();
    }
}
