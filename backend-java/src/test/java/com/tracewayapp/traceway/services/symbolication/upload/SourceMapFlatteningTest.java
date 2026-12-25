package com.tracewayapp.traceway.services.symbolication.upload;

import com.tracewayapp.traceway.app.Parts;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.storage.ObjectStore;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The scenarios of {@code sourcemapbackfill/backfill_test.go}. */
class SourceMapFlatteningTest {
    private static final Instant NOW = Instant.parse("2026-01-01T12:00:00Z");

    private final UUID project = UUID.randomUUID();
    private final String prefix = "sourcemaps/" + project + "/";
    private Db db;
    private ObservedStore store;

    @BeforeEach
    void open(@TempDir Path directory) throws Exception {
        db = Db.open(new Config(Storage.SQLITE, name -> name.equals("SQLITE_PATH") ? directory.resolve("traceway.db").toString() : ""));
        db.migrate();
        db.transaction(() -> db.main().jdbc().sql("INSERT INTO projects (id, name, token, framework, created_at) VALUES (:id, 'web', 't', 'react', :now)")
                .param("id", project).param("now", NOW).update());
        store = new ObservedStore(directory.resolve("storage"), 0);
    }

    private void upload(String version, String fileName, String content, Instant at) throws Exception {
        String key = prefix + version + "/" + fileName;
        db.transaction(() -> db.main().jdbc().sql("INSERT INTO source_maps (project_id, version, file_name, storage_key, file_size, uploaded_at) "
                        + "VALUES (:project_id, :version, :file_name, :key, :size, :at)")
                .param("project_id", project).param("version", version).param("file_name", fileName).param("key", key)
                .param("size", content.length()).param("at", at).update());
        if (!content.isEmpty()) {
            store.write(key, content.getBytes(StandardCharsets.UTF_8));
        }
    }

    private void run() {
        Parts.of(db).with(ObjectStore.class, store).get(SourceMapFlattening.class).run();
    }

    private int migrations() {
        return db.transaction(() -> db.main().jdbc().sql("SELECT COUNT(*) FROM source_map_flatten_migrations").query(Integer.class).single());
    }

    @Test
    void copiesTheLastUploadOfEveryFile() throws Exception {
        upload("v1", "app.js.map", "OLD", NOW.minusSeconds(7200));
        upload("v2", "app.js.map", "NEW", NOW.minusSeconds(3600));
        upload("v1", "assets/chunk.js.map", "CHUNK", NOW);
        run();
        assertEquals("NEW", store.text(prefix + "app.js.map"));
        assertEquals("CHUNK", store.text(prefix + "chunk.js.map"));
        assertEquals("OLD", store.text(prefix + "v1/app.js.map"));
        assertEquals(List.of(Duration.ofSeconds(15), Duration.ofSeconds(15)), store.limits);
        assertEquals(1, migrations());
    }

    @Test
    void leavesNewerUploadsAlone() throws Exception {
        upload("v1", "app.js.map", "STALE", NOW);
        store.write(prefix + "app.js.map", "FRESH".getBytes(StandardCharsets.UTF_8));
        run();
        assertEquals("FRESH", store.text(prefix + "app.js.map"));
        assertEquals(1, migrations());
    }

    @Test
    void movesAProjectOnce() throws Exception {
        upload("v1", "app.js.map", "FIRST", NOW);
        run();
        store.delete(prefix + "app.js.map");
        run();
        assertThrows(ObjectStore.NotFoundException.class, () -> store.read(prefix + "app.js.map"));
        assertEquals(1, migrations());
    }

    @Test
    void aLostOriginalDoesNotHoldTheProjectUp() throws Exception {
        upload("v1", "gone.js.map", "", NOW);
        run();
        assertEquals(1, migrations());
    }

    @Test
    void aProjectThatFailsIsTriedAgain() throws Exception {
        upload("v1", "app.js.map", "BODY", NOW);
        store.failing = prefix + "app.js.map";
        run();
        assertEquals(0, migrations());
        store.failing = null;
        run();
        assertEquals("BODY", store.text(prefix + "app.js.map"));
        assertEquals(1, migrations());
    }
}
