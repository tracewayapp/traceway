package com.tracewayapp.traceway.db;

import com.tracewayapp.traceway.config.Log;
import org.jdbi.v3.core.Handle;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.SortedMap;
import java.util.function.Supplier;
import java.util.zip.CRC32;

/**
 * Migrations of a PostgreSQL database with a ledger of their own: the server's, and one set for each extension that has tables.
 * The ledger is golang-migrate's, a row with the last version and a dirty flag, so the Go server can take over and back.
 *
 * @param table  the ledger
 * @param atomic runs the whole set in one transaction, so a failed installation leaves neither tables nor a dirty ledger. Every
 *               statement has to work in a transaction then
 */
public record PostgresMigrations(String table, List<File> files, boolean atomic) {
    public static final String DEFAULT_EXTENSION_TABLE = "schema_migrations_ext";
    private static final String CORE_TABLE = "schema_migrations";
    /** Shared by every server that migrates a set in one transaction, the Go and the Rust one included. */
    private static final long ATOMIC_LOCK = 824737010;

    /** @param name the file name without its version and {@code .up.sql} */
    record File(long version, String name, Supplier<String> sql) {
        static File of(String name, Supplier<String> sql) {
            int end = name.indexOf('_');
            return new File(Long.parseLong(name.substring(0, end)), name.substring(end + 1), sql);
        }
    }

    private record Ledger(long version, boolean dirty) {}

    static PostgresMigrations core() {
        return new PostgresMigrations(CORE_TABLE, Migrations.files("pg").stream()
                .map(file -> File.of(file.substring(0, file.length() - ".up.sql".length()), () -> Migrations.read("pg", file)))
                .toList(), false);
    }

    /** @param statements SQL by a name such as {@code 000001_create_notes}; the number is the version */
    public static PostgresMigrations of(String table, SortedMap<String, String> statements, boolean atomic) {
        return new PostgresMigrations(table, statements.entrySet().stream()
                .map(e -> File.of(e.getKey(), e::getValue)).toList(), atomic);
    }

    void run(Database pg) {
        try (Handle h = pg.open()) {
            if (atomic) {
                h.useTransaction(this::runAtomically);
            } else {
                runStepwise(h);
            }
        }
    }

    private void runStepwise(Handle h) {
        String names = h.createQuery("SELECT current_schema() || '|' || current_database()").mapTo(String.class).one();
        int split = names.indexOf('|');
        long lock = advisoryLockId(names.substring(split + 1), names.substring(0, split), table);
        h.execute("SELECT pg_advisory_lock(" + lock + ")");
        try {
            h.execute("CREATE TABLE IF NOT EXISTS " + quoted() + " (version bigint not null primary key, dirty boolean not null)");
            Optional<Ledger> ledger = h.createQuery("SELECT version, dirty FROM " + quoted() + " LIMIT 1")
                    .map((row, _) -> new Ledger(row.getLong("version"), row.getBoolean("dirty"))).findOne();
            if (ledger.isPresent() && ledger.get().dirty()) {
                throw failed("Dirty database version " + ledger.get().version() + ". Fix and force version.", null);
            }
            long applied = ledger.map(Ledger::version).orElse(-1L);
            if (applied >= 0 && files.stream().noneMatch(file -> file.version() == applied)) {
                throw failed("no migration found for version " + applied, null);
            }
            files.stream().filter(file -> file.version() > applied).forEach(file -> step(h, file));
        } finally {
            h.execute("SELECT pg_advisory_unlock(" + lock + ")");
        }
    }

    private void step(Handle h, File file) {
        Log.logf("migrations: %s Read and execute %d/u %s", label(), file.version(), file.name());
        record(h, file.version(), true);
        try {
            Migrations.raw(h, file.sql().get());
        } catch (RuntimeException e) {
            throw failed("migration failed in line 0: " + e.getMessage(), e);
        }
        record(h, file.version(), false);
        Log.logf("migrations: %s Finished %d/u %s", label(), file.version(), file.name());
    }

    private void record(Handle h, long version, boolean dirty) {
        h.useTransaction(tx -> {
            tx.execute("TRUNCATE " + quoted());
            write(tx, version, dirty);
        });
    }

    private void write(Handle tx, long version, boolean dirty) {
        tx.createUpdate("INSERT INTO " + quoted() + " (version, dirty) VALUES (:version, :dirty)")
                .bind("version", version).bind("dirty", dirty).execute();
    }

    private void runAtomically(Handle tx) {
        tx.execute("SELECT pg_advisory_xact_lock(" + ATOMIC_LOCK + ")");
        tx.execute("CREATE TABLE IF NOT EXISTS " + quoted() + " (version bigint PRIMARY KEY, dirty boolean NOT NULL)");
        List<Ledger> ledger = tx.createQuery("SELECT version, dirty FROM " + quoted())
                .map((row, _) -> new Ledger(row.getLong("version"), row.getBoolean("dirty"))).list();
        if (ledger.size() > 1 || ledger.stream().anyMatch(row -> row.dirty() || row.version() <= 0)) {
            throw new IllegalStateException("extension migration failed: incomplete or inconsistent migration history in " + table);
        }
        long applied = ledger.isEmpty() ? 0 : ledger.getFirst().version();
        if (applied != 0 && files.stream().noneMatch(file -> file.version() == applied)) {
            throw new IllegalStateException("extension migration failed: " + table + " version " + applied + " is unknown to this binary");
        }
        List<File> missing = files.stream().filter(file -> file.version() > applied).toList();
        for (File file : missing) {
            try {
                Migrations.raw(tx, file.sql().get());
            } catch (RuntimeException e) {
                throw new IllegalStateException("extension migration failed: " + table + " migration " + file.version() + ": " + e.getMessage(), e);
            }
        }
        OptionalLong latest = missing.stream().mapToLong(File::version).max();
        if (latest.isPresent()) {
            tx.execute("DELETE FROM " + quoted());
            write(tx, latest.getAsLong(), false);
        }
    }

    private boolean isCore() {
        return table.equals(CORE_TABLE);
    }

    private String label() {
        return isCore() ? "postgres" : "postgres extension " + table;
    }

    private IllegalStateException failed(String reason, Throwable cause) {
        String what = isCore() ? "postgres migration failed: " : "extension migration failed: extension postgres migration failed: ";
        return new IllegalStateException(what + reason, cause);
    }

    private String quoted() {
        return '"' + table.replace("\"", "\"\"") + '"';
    }

    /** golang-migrate's {@code GenerateAdvisoryLockId}, which keeps two servers from migrating at once. */
    static long advisoryLockId(String database, String schema, String table) {
        CRC32 crc = new CRC32();
        crc.update((schema + "\0" + table + "\0" + database).getBytes(StandardCharsets.UTF_8));
        return (crc.getValue() * 1486364155L) & 0xffffffffL;
    }
}
