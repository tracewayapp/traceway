package com.tracewayapp.traceway.services.slo;

import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Dialect;
import com.tracewayapp.traceway.db.ResourceFiles;
import com.tracewayapp.traceway.repositories.transactional.SloShardRepository;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Needs a database, in which it uses a schema of its own: {@code TEST_POSTGRES_JDBC=jdbc:postgresql://host:port/name?user=...}. */
@EnabledIfEnvironmentVariable(named = "TEST_POSTGRES_JDBC", matches = ".+")
class ShardsPostgresTest {
    private static final Duration POLL = Duration.ofSeconds(30);

    private final String schema = "slo_shards_" + UUID.randomUUID().toString().replace("-", "");
    private final HikariDataSource pool = new HikariDataSource();
    private Db db;

    @BeforeEach
    void migrate() throws Exception {
        pool.setJdbcUrl(System.getenv("TEST_POSTGRES_JDBC"));
        pool.setConnectionInitSql("SET search_path TO " + schema);
        db = Db.of(Storage.PGCH, new Database("main", Dialect.POSTGRES, pool, Database.TimeText.NATIVE), null, null);
        execute("CREATE SCHEMA " + schema);
        for (String file : List.of("0157_create_slo_workers.up.sql", "0158_create_slo_shard_leases.up.sql")) {
            execute(new String(ResourceFiles.read("migrations/pg/" + file), StandardCharsets.UTF_8));
        }
    }

    @AfterEach
    void drop() {
        execute("DROP SCHEMA " + schema + " CASCADE");
        pool.close();
    }

    private Shards shards() {
        return new Shards(new SloShardRepository(db.main().jdbc()), db, POLL);
    }

    private void execute(String sql) {
        db.main().jdbc().sql(sql).update();
    }

    private int count(String sql) {
        return db.main().jdbc().sql(sql).query(Integer.class).single();
    }

    @Test
    void instancesShareTheShardsAndTakeOverFromOneThatIsGone() {
        Shards first = shards();
        assertEquals(Shards.COUNT, first.claim().size());
        String firstOwner = db.main().jdbc().sql("SELECT owner FROM slo_workers").query(String.class).single();
        Shards second = shards();
        assertEquals(Set.of(), second.claim(), "a new instance waits until shards are given up");

        Set<Integer> a = first.claim();
        Set<Integer> b = second.claim();
        assertEquals(Shards.COUNT / 2, a.size());
        assertEquals(Shards.COUNT / 2, b.size());
        assertTrue(Collections.disjoint(a, b));
        Set<Integer> all = new HashSet<>(a);
        all.addAll(b);
        assertEquals(Shards.COUNT, all.size());
        assertEquals(2, second.instances());

        execute("UPDATE slo_workers SET seen_at = now() - interval '1 hour' WHERE owner <> '" + firstOwner + "'");
        execute("UPDATE slo_shard_leases SET expires_at = now() - interval '1 second' WHERE owner <> '" + firstOwner + "'");
        assertEquals(Shards.COUNT, first.claim().size());
        assertEquals(1, first.instances());
    }

    @Test
    void stoppingHandsTheShardsToTheNextInstanceAtOnce() {
        Shards old = shards();
        Shards next = shards();
        assertEquals(Shards.COUNT, old.claim().size());
        assertEquals(Set.of(), next.claim());

        old.stop();
        assertEquals(Set.of(), old.claim(), "a stopped instance claims nothing");
        assertEquals(0, count("SELECT COUNT(*) FROM slo_shard_leases"));

        assertEquals(Shards.COUNT, next.claim().size());
        assertEquals(1, next.instances());
    }

    @Test
    void renewingKeepsTheLeasesOfALongTick() {
        Shards shards = shards();
        shards.claim();
        execute("UPDATE slo_shard_leases SET expires_at = now() + interval '1 second'");
        shards.renew();
        assertEquals(Shards.COUNT, count("SELECT COUNT(*) FROM slo_shard_leases WHERE expires_at > now() + interval '4 minutes'"));
    }
}
