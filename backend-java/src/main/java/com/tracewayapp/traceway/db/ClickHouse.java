package com.tracewayapp.traceway.db;

import com.fasterxml.jackson.databind.JsonNode;
import com.github.luben.zstd.RecyclingBufferPool;
import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdInputStreamNoFinalizer;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Env;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.clickhouse.InsertStatement;
import com.tracewayapp.traceway.db.clickhouse.Literals;
import com.tracewayapp.traceway.db.clickhouse.ResultRows;
import com.tracewayapp.traceway.db.clickhouse.TableTypes;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.monitoring.StatementSpans;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.ConnectException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * ClickHouse over its HTTP interface. The Go server speaks the native protocol on CLICKHOUSE_SERVER (port 9000);
 * this client derives the HTTP address from it ({@code http://host:8123} when CLICKHOUSE_TLS=false, else
 * {@code https://host:8443}) unless CLICKHOUSE_HTTP_URL names it.
 *
 * <p>{@link #read} and {@link #insert} are what the telemetry repositories use: {@code ?} placeholders filled in as the Go
 * driver does and rows in ClickHouse's binary format. {@link #query} binds ClickHouse's own {@code {name:Type}} placeholders
 * and answers JSON, which is handy for the system tables.
 */
public final class ClickHouse {
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration REQUEST_TIMEOUT = Duration.ofMinutes(5);
    /** Go's {@code max_execution_time}: how long the server works on a statement. */
    private static final int MAX_EXECUTION_SECONDS = 60;
    /** Go's {@code chdb.PoolSize}. */
    private static final int MAX_REQUESTS = 64;
    private static final int CONNECT_ATTEMPTS = 3;
    /** An insert of a few rows is not worth compressing. */
    private static final int COMPRESSED_FROM = 4 << 10;

    /** ClickHouse error codes worth a retry (Go's transientClickHouseCodes); ingest answers them 503. */
    public static final Set<Integer> TRANSIENT_CODES =
            Set.of(159, 160, 164, 202, 203, 209, 210, 236, 241, 242, 243, 252, 319, 394, 425, 999);

    /**
     * A read may change its other settings (2) and is stopped when the connection closes, so a request that hits its deadline
     * or whose thread is interrupted does not leave a scan behind.
     */
    private static final Map<String, String> READ_SETTINGS =
            Map.of("readonly", "2", "cancel_http_readonly_queries_on_client_close", "1");

    private static volatile boolean asyncInsertsByDefault;
    private static volatile int asyncInsertConnections;

    private final HttpClient client;
    private final int maxRequests;
    private final Semaphore requests;
    private final String url;
    private final String authorization;
    private final String database;
    private final StatementSpans.Target statements;
    private final TableTypes tables = new TableTypes(this);
    private final Map<String, String> insertSettings;

    /** A failed statement. {@link #transient_()} marks errors ingest should answer with 503 + Retry-After. */
    public static final class ClickHouseException extends IOException {
        private static final long serialVersionUID = 1L;
        private final Integer code;
        private final boolean transientError;

        public ClickHouseException(String message, Integer code, boolean transientError) {
            super(message);
            this.code = code;
            this.transientError = transientError;
        }

        private static ClickHouseException unavailable(String reason) {
            return new ClickHouseException("clickhouse unavailable: " + reason, null, true);
        }

        public Integer code() {
            return code;
        }

        public boolean transient_() {
            return transientError;
        }
    }

    /** Reads a result while it arrives; what it returns must not need the rows any more. */
    @FunctionalInterface
    public interface Reader<T> {
        T read(ResultRows rows) throws IOException;
    }

    /**
     * Turns async inserts on for an application that extends the server, unless {@code CH_ASYNC_INSERT} says otherwise. An
     * insert then waits for a flush it shares, so more of them at once cost no parts.
     */
    public static void useAsyncInserts(int connections) {
        asyncInsertsByDefault = true;
        asyncInsertConnections = connections;
    }

    public ClickHouse(String url, String user, String password, String database) {
        this.client = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_1_1)
                .build();
        this.url = url;
        this.authorization = "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
        this.database = database;
        this.statements = new StatementSpans.Target("clickhouse", database);
        this.insertSettings = InsertStatement.settings(Env.get("CH_ASYNC_INSERT"), asyncInsertsByDefault);
        this.maxRequests = insertSettings.isEmpty() ? MAX_REQUESTS : Math.max(MAX_REQUESTS, asyncInsertConnections);
        this.requests = new Semaphore(maxRequests);
    }

    public static ClickHouse fromConfig(Config cfg) {
        String explicit = Env.get("CLICKHOUSE_HTTP_URL");
        String url = httpUrl(explicit, cfg.clickhouseServer, cfg.clickhouseTLS);
        if (explicit.isEmpty()) {
            Log.logf("ClickHouse: using the HTTP interface at %s, derived from CLICKHOUSE_SERVER and CLICKHOUSE_TLS; set CLICKHOUSE_HTTP_URL to override", url);
        }
        String user = cfg.clickhouseUsername.isEmpty() ? "default" : cfg.clickhouseUsername;
        String db = cfg.clickhouseDatabase.isEmpty() ? "traceway" : cfg.clickhouseDatabase;
        return new ClickHouse(url, user, cfg.clickhousePassword, db);
    }

    static String httpUrl(String explicit, String server, String tls) {
        if (!explicit.isEmpty()) {
            return explicit;
        }
        String s = server.isEmpty() ? "localhost:9000" : server;
        String host = s;
        int colon = s.lastIndexOf(':');
        if (colon >= 0 && s.substring(colon + 1).chars().allMatch(Character::isDigit)) {
            host = s.substring(0, colon);
        }
        return tls.equals("false") ? "http://" + host + ":8123" : "https://" + host + ":8443";
    }

    /** How many requests hold a connection right now. */
    public int requestsInFlight() {
        return maxRequests - requests.availablePermits();
    }

    public String database() {
        return database;
    }

    /** Runs a statement that returns nothing (DDL, INSERT ... VALUES, ALTER). */
    public void exec(String sql) throws IOException {
        exec(sql, List.of(), Map.of());
    }

    /** The same with {@code ?} placeholders and settings of its own. */
    public void exec(String sql, List<Object> args, Map<String, String> settings) throws IOException {
        String bound = args.isEmpty() ? sql : Literals.bind(sql, args);
        traced(sql, () -> {
            send(new Statement(bound, null, settings, REQUEST_TIMEOUT)).close();
            return null;
        });
    }

    /** Writes rows, all of them or none. {@code values} returns a row's values in column order. */
    public <T> void insert(InsertStatement insert, List<T> rows, Function<T, Object[]> values) throws IOException {
        insert(insert, rows, values, null);
    }

    /** @param limit how long it may take, null for as long as any statement */
    public <T> void insert(InsertStatement insert, List<T> rows, Function<T, Object[]> values, Duration limit) throws IOException {
        if (rows.isEmpty()) {
            return;
        }
        byte[] data = insert.encode(tables.of(insert.table()), rows, values);
        traced(insert.text(), () -> {
            send(new Statement(insert.text() + " FORMAT RowBinary", data, insertSettings, limit)).close();
            return null;
        });
    }

    /**
     * Runs a SELECT.
     *
     * @param sql   with {@code ?} placeholders, as it is reported to a monitoring project
     * @param limit how long it may take, null for as long as any statement
     */
    public <T> T read(String sql, List<Object> args, Duration limit, Reader<T> reader) throws IOException {
        return traced(sql, () -> lookup(sql, args, limit, reader));
    }

    /** {@link #read} for what this client itself has to know, which no monitoring project is told about. */
    public <T> T lookup(String sql, List<Object> args, Duration limit, Reader<T> reader) throws IOException {
        String bound = Literals.bind(sql, args) + " FORMAT RowBinaryWithNamesAndTypes";
        try (ResultRows rows = new ResultRows(select(new Statement(bound, null, READ_SETTINGS, limit)))) {
            return reader.read(rows);
        }
    }

    /** A SELECT with {@code {name:Type}} placeholders; each row is a JSON object (JSONEachRow). */
    public List<JsonNode> query(String sql, Map<String, Object> params) throws IOException {
        return query(sql, params, null);
    }

    public List<JsonNode> query(String sql, Map<String, Object> params, Duration timeout) throws IOException {
        Map<String, String> settings = new LinkedHashMap<>(READ_SETTINGS);
        params.forEach((name, value) -> settings.put("param_" + name, String.valueOf(value)));
        return traced(sql, () -> {
            List<JsonNode> rows = new ArrayList<>();
            try (BufferedReader lines = new BufferedReader(new InputStreamReader(
                    select(new Statement(sql + " FORMAT JSONEachRow", null, settings, timeout)), StandardCharsets.UTF_8))) {
                for (String line = lines.readLine(); line != null; line = lines.readLine()) {
                    if (!line.isBlank()) {
                        rows.add(GoJson.MAPPER.readTree(line));
                    }
                }
            }
            return rows;
        });
    }

    public List<JsonNode> query(String sql) throws IOException {
        return query(sql, Map.of());
    }

    @FunctionalInterface
    private interface Call<T> {
        T run() throws IOException;
    }

    private <T> T traced(String sql, Call<T> call) throws IOException {
        StatementSpans.Execution execution = statements.start(sql);
        try {
            T result = call.run();
            execution.executed(null);
            return result;
        } catch (IOException | RuntimeException e) {
            execution.executed(e);
            throw e;
        }
    }

    /** @param data the rows of an insert, else null */
    private record Statement(String sql, byte[] data, Map<String, String> settings, Duration limit) {}

    /** A read can be sent again when its connection turns out to be one the server had closed. */
    private InputStream select(Statement statement) throws IOException {
        try {
            return send(statement);
        } catch (ClickHouseException e) {
            if (e.code() != null || e.getCause() instanceof HttpTimeoutException || Thread.currentThread().isInterrupted()) {
                throw e;
            }
            return send(statement);
        }
    }

    private InputStream send(Statement statement) throws IOException {
        HttpRequest request = request(statement);
        HttpResponse<InputStream> response = exchange(request);
        InputStream body = decoded(response);
        if (response.statusCode() / 100 == 2) {
            return body;
        }
        try (body) {
            throw failure(response, new String(body.readAllBytes(), StandardCharsets.UTF_8).trim());
        }
    }

    /** The server answers once the whole result is there, so an error is a status and never the end of a result. */
    private HttpRequest request(Statement statement) {
        Duration limit = statement.limit() == null ? REQUEST_TIMEOUT : statement.limit();
        Map<String, String> query = new LinkedHashMap<>();
        query.put("database", database);
        query.put("date_time_input_format", "best_effort");
        query.put("output_format_json_quote_64bit_integers", "0");
        query.put("session_timezone", "UTC");
        query.put("wait_end_of_query", "1");
        query.put("enable_http_compression", "1");
        byte[] body = statement.data();
        if (body != null || statement.settings().containsKey("readonly")) {
            query.put("max_execution_time", Long.toString(Math.clamp(limit.plusMillis(999).toSeconds(), 1, MAX_EXECUTION_SECONDS)));
        }
        query.putAll(statement.settings());
        if (body == null) {
            body = statement.sql().getBytes(StandardCharsets.UTF_8);
        } else {
            query.put("query", statement.sql());
        }
        StringBuilder target = new StringBuilder(url).append(url.contains("?") ? "&" : "/?");
        String separator = "";
        for (var setting : query.entrySet()) {
            target.append(separator).append(URLEncoder.encode(setting.getKey(), StandardCharsets.UTF_8)).append('=')
                    .append(URLEncoder.encode(setting.getValue(), StandardCharsets.UTF_8));
            separator = "&";
        }
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(target.toString()))
                .timeout(limit)
                .header("Authorization", authorization)
                .header("Accept-Encoding", "zstd");
        if (statement.data() != null && body.length > COMPRESSED_FROM) {
            body = Zstd.compress(body, 1);
            request.header("Content-Encoding", "zstd");
        }
        return request.POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
    }

    private HttpResponse<InputStream> exchange(HttpRequest request) throws ClickHouseException {
        try {
            if (!requests.tryAcquire(CONNECT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                throw ClickHouseException.unavailable("acquire conn timeout");
            }
            try {
                for (int attempt = 1; ; attempt++) {
                    try {
                        return client.send(request, HttpResponse.BodyHandlers.ofInputStream());
                    } catch (ConnectException e) {
                        // Nothing was sent, so even an insert can be tried again.
                        if (attempt == CONNECT_ATTEMPTS) {
                            throw e;
                        }
                        Thread.sleep(50L * attempt);
                    }
                }
            } finally {
                requests.release();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw ClickHouseException.unavailable("interrupted");
        } catch (ClickHouseException e) {
            throw e;
        } catch (IOException e) {
            ClickHouseException failure = ClickHouseException.unavailable(e.getMessage() == null ? e.toString() : e.getMessage());
            failure.initCause(e);
            throw failure;
        }
    }

    private static InputStream decoded(HttpResponse<InputStream> response) throws IOException {
        return response.headers().firstValue("Content-Encoding").filter("zstd"::equals).isPresent()
                ? new ZstdInputStreamNoFinalizer(response.body(), RecyclingBufferPool.INSTANCE) : response.body();
    }

    private static ClickHouseException failure(HttpResponse<?> response, String text) {
        Integer code = response.headers().firstValue("X-ClickHouse-Exception-Code").map(String::trim)
                .filter(value -> value.matches("\\d{1,9}")).map(Integer::valueOf).orElse(null);
        boolean transientError = code == null ? Set.of(429, 502, 503, 504).contains(response.statusCode())
                // One insert into too many partitions has the code of a table with too many parts, but no retry helps it.
                : TRANSIENT_CODES.contains(code) && !(code == 252 && text.contains("partitions for single INSERT block"));
        return new ClickHouseException(DriverErrors.clickHouse(code, text), code, transientError);
    }
}
