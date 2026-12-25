package com.tracewayapp.traceway.services.notifications;

import com.tracewayapp.traceway.db.Db;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** What a failing listener of an embedding application does to the alert and to the other listeners. */
@ExtendWith(ClosesDatabases.class)
class AlertListenersTest {
    private static final AlertListener.Alert ALERT = new AlertListener.Alert(UUID.randomUUID(), 1, "delivery", "check_down", "",
            "subject", "body");

    private Db db;

    @BeforeEach
    void start(@TempDir Path dir) throws Exception {
        db = new TestServer(dir, Map.of()).db;
        db.main().execute("CREATE TABLE heard (name TEXT PRIMARY KEY)");
    }

    private void hear(String name) {
        db.main().jdbc().sql("INSERT INTO heard (name) VALUES (?)").param(name).update();
    }

    private List<String> heard(AlertListener... listeners) {
        AlertListeners alertListeners = new AlertListeners(db.main().transactionManager(), List.of(listeners));
        db.transaction(() -> {
            hear("the alert");
            alertListeners.fired(ALERT);
            return null;
        });
        return db.main().jdbc().sql("SELECT name FROM heard ORDER BY name").query(String.class).list();
    }

    @Test
    void aFailingListenerLosesItsOwnRowsOnly() {
        assertEquals(List.of("last", "the alert"), heard(_ -> {
            hear("first");
            hear("the alert");
        }, _ -> hear("last")));
    }

    @Test
    void aFailureInATransactionOfTheListenerDoesNotSpoilTheAlert() {
        assertEquals(List.of("last", "the alert"), heard(_ -> db.transaction(() -> {
            hear("first");
            throw new IllegalStateException("broken");
        }), _ -> hear("last")));
    }
}
