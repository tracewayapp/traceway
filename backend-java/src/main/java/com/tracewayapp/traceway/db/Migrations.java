package com.tracewayapp.traceway.db;

import com.fasterxml.jackson.databind.JsonNode;
import com.tracewayapp.traceway.config.Log;
import org.jdbi.v3.core.Handle;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The Go server's migration runners over its own SQL files (packaged under {@code migrations/}), with the same
 * ledgers, so one database moves between the Go, Rust and Java servers in either direction.
 *
 * <ul>
 *   <li>SQLite (main and telemetry) and DuckDB: {@code runMigrationsOn}, a {@code schema_migrations(version TEXT)}
 *       row per applied file, each file split on semicolons outside quotes and run in one transaction.</li>
 *   <li>PostgreSQL and ClickHouse: golang-migrate's ledger, {@code schema_migrations} holding the last version and a
 *       dirty flag; each file runs whole as one statement.</li>
 * </ul>
 */
public final class Migrations {
    private static final List<PostgresMigrations> EXTENSIONS = new CopyOnWriteArrayList<>();

    private Migrations() {}

    static final String SQLITE_TRACKING_DDL = """
            CREATE TABLE IF NOT EXISTS %s (
            	version TEXT PRIMARY KEY,
            	applied_at DATETIME DEFAULT (datetime('now'))
            )""";

    static final String DUCKDB_TRACKING_DDL = """
            CREATE TABLE IF NOT EXISTS %s (
            	version VARCHAR PRIMARY KEY,
            	applied_at TIMESTAMP DEFAULT now()
            )""";

    /** Files of a migrations directory ({@code sqlite}, {@code pg}, ...), sorted by name. */
    public static List<String> files(String dir) {
        List<String> out = new ArrayList<>();
        for (String name : ResourceFiles.list("migrations/" + dir)) {
            if (name.endsWith(".up.sql")) {
                out.add(name);
            }
        }
        return out;
    }

    static String read(String dir, String file) {
        byte[] data = ResourceFiles.read("migrations/" + dir + "/" + file);
        if (data == null) {
            throw new IllegalStateException("missing migration " + dir + "/" + file);
        }
        return new String(data, StandardCharsets.UTF_8);
    }

    /** {@code runMigrationsOn}: SQLite and DuckDB. */
    public static void runEmbedded(Database target, String dir, String trackingDdl) {
        String table = "schema_migrations";
        try (Handle h = target.open()) {
            h.execute(String.format(trackingDdl, table));
            for (String file : files(dir)) {
                String version = file.substring(0, file.length() - ".up.sql".length());
                int count = h.createQuery("SELECT COUNT(*) FROM " + table + " WHERE version = ?")
                        .bind(0, version).mapTo(Integer.class).one();
                if (count > 0) {
                    continue;
                }
                String content = read(dir, file);
                Log.logf("migrations: applying %s/%s", dir, version);
                long started = System.nanoTime();
                h.begin();
                try {
                    for (String stmt : splitStatements(content)) {
                        stmt = stmt.strip();
                        if (stmt.isEmpty()) {
                            continue;
                        }
                        raw(h, stmt);
                    }
                    h.createUpdate("INSERT INTO " + table + " (version) VALUES (?)").bind(0, version).execute();
                    h.commit();
                } catch (RuntimeException e) {
                    h.rollback();
                    throw new IllegalStateException("failed to execute migration " + file + ": " + e.getMessage(), e);
                }
                Log.logf("migrations: applied %s/%s in %dms", dir, version, (System.nanoTime() - started) / 1_000_000);
            }
        }
    }

    /** {@code splitStatements}: semicolons outside single and double quotes end a statement. */
    public static List<String> splitStatements(String content) {
        List<String> statements = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < content.length(); i++) {
            char ch = content.charAt(i);
            if (inSingle) {
                current.append(ch);
                if (ch == '\'') {
                    if (i + 1 < content.length() && content.charAt(i + 1) == '\'') {
                        current.append(content.charAt(++i));
                    } else {
                        inSingle = false;
                    }
                }
            } else if (inDouble) {
                current.append(ch);
                if (ch == '"') {
                    if (i + 1 < content.length() && content.charAt(i + 1) == '"') {
                        current.append(content.charAt(++i));
                    } else {
                        inDouble = false;
                    }
                }
            } else if (ch == '\'') {
                inSingle = true;
                current.append(ch);
            } else if (ch == '"') {
                inDouble = true;
                current.append(ch);
            } else if (ch == ';') {
                statements.add(current.toString());
                current.setLength(0);
            } else {
                current.append(ch);
            }
        }
        statements.add(current.toString());
        return statements;
    }

    /** Runs SQL verbatim over JDBC: JDBI would read {@code :name} in a migration as a parameter. */
    static void raw(Handle h, String sql) {
        try (java.sql.Statement st = h.getConnection().createStatement()) {
            st.execute(sql);
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    static long version(String file) {
        int us = file.indexOf('_');
        return Long.parseLong(us < 0 ? file : file.substring(0, us));
    }

    /** Adds tables of an extension, which are migrated after the server's own. Call it before the server starts. */
    public static void addPostgres(PostgresMigrations extension) {
        EXTENSIONS.add(extension);
    }

    public static void runPostgres(Database pg) {
        PostgresMigrations.core().run(pg);
        EXTENSIONS.forEach(extension -> extension.run(pg));
    }

    /** golang-migrate against ClickHouse (MergeTree ledger ordered by a nanosecond sequence). */
    public static void runClickHouse(ClickHouse ch) throws IOException {
        List<JsonNode> exists = ch.query("SELECT name FROM system.tables WHERE database = currentDatabase() AND name = 'schema_migrations'");
        long applied = -1;
        if (exists.isEmpty()) {
            ch.exec("CREATE TABLE IF NOT EXISTS schema_migrations (version Int64, dirty UInt8, sequence UInt64) Engine=MergeTree ORDER BY sequence");
        } else {
            List<JsonNode> rows = ch.query("SELECT version, dirty FROM schema_migrations ORDER BY sequence DESC LIMIT 1");
            if (!rows.isEmpty()) {
                applied = rows.getFirst().get("version").asLong();
                if (rows.getFirst().get("dirty").asInt() != 0) {
                    throw new IllegalStateException("clickhouse migrations failed: Dirty database version " + applied + ". Fix and force version.");
                }
            }
        }
        List<String> files = files("ch");
        final long current = applied;
        if (current >= 0 && files.stream().noneMatch(f -> version(f) == current)) {
            throw new IllegalStateException("clickhouse migrations failed: no migration found for version " + current);
        }
        for (String file : files) {
            long v = version(file);
            if (v <= applied) {
                continue;
            }
            Log.logf("migrations: clickhouse Read and execute %d/u %s", v, file.substring(file.indexOf('_') + 1, file.length() - 7));
            ch.exec("INSERT INTO schema_migrations (version, dirty, sequence) VALUES (" + v + ", 1, " + nanos() + ")");
            ch.exec(read("ch", file));
            ch.exec("INSERT INTO schema_migrations (version, dirty, sequence) VALUES (" + v + ", 0, " + nanos() + ")");
            Log.logf("migrations: clickhouse Finished %d/u %s", v, file.substring(file.indexOf('_') + 1, file.length() - 7));
        }
    }

    private static long nanos() {
        java.time.Instant now = java.time.Instant.now();
        return now.getEpochSecond() * 1_000_000_000L + now.getNano();
    }
}
