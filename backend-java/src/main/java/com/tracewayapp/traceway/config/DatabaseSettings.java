package com.tracewayapp.traceway.config;

/**
 * Where the databases are.
 *
 * @param usesPostgres whether the main database is PostgreSQL, else it is SQLite
 */
public record DatabaseSettings(boolean usesPostgres, Postgres postgres, ClickHouse clickHouse, Sqlite sqlite, DuckDb duckDb) {
    /**
     * How long the log of DuckDB gets until it moves into the file. Each time DuckDB compresses its last 122,880 rows of a table
     * again, which with its own 16 MB takes most of the time of an upload.
     */
    private static final String DUCKDB_CHECKPOINT = "128MB";

    public record Postgres(String host, String port, String database, String username, String password, String sslMode) {}

    /** @param database {@code ""} for the default database of the user */
    public record ClickHouse(String url, boolean urlIsDerived, String database, String username, String password) {}

    /** @param cacheMegabytes the page cache of each connection to the telemetry database */
    public record Sqlite(String path, long cacheMegabytes) {}

    /** Limits of the engine, {@code ""} for what it chooses itself. */
    public record DuckDb(String memoryLimit, String threads, String checkpointThreshold) {}

    static DatabaseSettings of(Storage storage, Variables env) {
        return new DatabaseSettings(
                storage == Storage.PGCH || !env.text("DB_TYPE", "sqlite").equals("sqlite"),
                new Postgres(env.text("POSTGRES_HOST"), env.text("POSTGRES_PORT", "5432"), env.text("POSTGRES_DATABASE"),
                        env.text("POSTGRES_USERNAME"), env.text("POSTGRES_PASSWORD"), env.text("POSTGRES_SSLMODE", "disable")),
                clickHouse(env),
                new Sqlite(env.text("SQLITE_PATH", "./traceway.db"), env.megabytes("SQLITE_CACHE_SIZE_MB", 512) / (1024 * 1024)),
                new DuckDb(env.text("DUCKDB_MEMORY_LIMIT").trim(), env.text("DUCKDB_THREADS").trim(),
                        env.text("DUCKDB_CHECKPOINT_THRESHOLD", DUCKDB_CHECKPOINT).trim()));
    }

    /** {@code CLICKHOUSE_SERVER} is the address of the native protocol, which other servers speak; this one uses HTTP. */
    private static ClickHouse clickHouse(Variables env) {
        String url = env.text("CLICKHOUSE_HTTP_URL");
        boolean derived = url.isEmpty();
        if (derived) {
            String host = env.text("CLICKHOUSE_SERVER", "localhost:9000").replaceFirst(":[0-9]*$", "");
            url = env.text("CLICKHOUSE_TLS").equals("false") ? "http://" + host + ":8123" : "https://" + host + ":8443";
        }
        return new ClickHouse(url, derived, env.text("CLICKHOUSE_DATABASE"), env.text("CLICKHOUSE_USERNAME", "default"),
                env.text("CLICKHOUSE_PASSWORD"));
    }
}
