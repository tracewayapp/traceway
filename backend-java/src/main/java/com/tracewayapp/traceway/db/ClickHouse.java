package com.tracewayapp.traceway.db;

import com.github.luben.zstd.RecyclingBufferPool;
import com.github.luben.zstd.ZstdCompressCtx;
import com.github.luben.zstd.ZstdInputStreamNoFinalizer;
import com.tracewayapp.traceway.config.DatabaseSettings;
import com.tracewayapp.traceway.config.Env;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.clickhouse.ColumnType;
import com.tracewayapp.traceway.db.clickhouse.InsertBlock;
import com.tracewayapp.traceway.db.clickhouse.InsertStatement;
import com.tracewayapp.traceway.db.clickhouse.Literals;
import com.tracewayapp.traceway.db.clickhouse.NativeBlock;
import com.tracewayapp.traceway.db.clickhouse.ResultRows;
import com.tracewayapp.traceway.db.clickhouse.ServerAnswer;
import com.tracewayapp.traceway.db.clickhouse.ServerConnections;
import com.tracewayapp.traceway.db.clickhouse.TableTypes;
import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.monitoring.StatementSpans;
import com.tracewayapp.traceway.net.Tls;
import com.tracewayapp.traceway.util.Lz4;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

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
    /** Of inserts and of answers. */
    private static final String ENCODING = Lz4.isAvailable() ? "lz4" : "zstd";
    /** Compressors that are kept, each with about a megabyte of memory. */
    private static final int MAX_COMPRESSORS = 4;
    /** Buffers for the rows of several uploads that are kept, each with up to 8 MB of memory. */
    private static final int MAX_JOINERS = 4;
    /** How much is read of the answer to a statement without a result. */
    private static final int MAX_ANSWER = 1 << 20;
    private static final Pattern EXCEPTION = Pattern.compile("Code: (\\d{1,9})\\. DB::Exception");

    /** ClickHouse error codes worth a retry (Go's transientClickHouseCodes); ingest answers them 503. */
    public static final Set<Integer> TRANSIENT_CODES =
            Set.of(159, 160, 164, 202, 203, 209, 210, 236, 241, 242, 243, 252, 319, 394, 425, 999);

    /**
     * A read may change its other settings (2) and is stopped when the connection closes, so a request that hits its deadline
     * or whose thread is interrupted does not leave a scan behind.
     */
    private static final Map<String, String> READ_SETTINGS =
            Map.of("readonly", "2", "cancel_http_readonly_queries_on_client_close", "1");

    private final ServerConnections connections;
    private final int maxRequests;
    private final Semaphore requests;
    /** The start of every request line: the path of the server, up to the first setting. */
    private final String path;
    /** The headers of every request. */
    private final String headers;
    private final String database;
    private final StatementSpans.Target statements;
    private final TableTypes tables = new TableTypes(this);
    private final Map<String, String> asyncInsertSettings;
    /** Null until the first insert, see {@link InsertStatement#INDEX_ON_INSERT}. */
    private volatile Map<String, String> insertSettings;
    /** The head of each insert statement without a limit, compressed and not: there is a fixed number of them. */
    private final Map<String, byte[]> insertHeads = new ConcurrentHashMap<>();
    private final Map<String, byte[]> compressedInsertHeads = new ConcurrentHashMap<>();
    /** The head of a read by the seconds it may take. */
    private final AtomicReferenceArray<byte[]> readHeads = new AtomicReferenceArray<>(MAX_EXECUTION_SECONDS + 1);
    private final BlockingQueue<ZstdCompressCtx> compressors = new ArrayBlockingQueue<>(MAX_COMPRESSORS);
    private final BlockingQueue<InsertBlock.Joiner> joiners = new ArrayBlockingQueue<>(MAX_JOINERS);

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

        private static ClickHouseException unavailable(IOException cause) {
            ClickHouseException failure = unavailable(cause.getMessage() == null ? cause.toString() : cause.getMessage());
            failure.initCause(cause);
            return failure;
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

    public ClickHouse(String url, String user, String password, String database, AsyncInserts asyncInserts) {
        URI address = URI.create(url);
        this.connections = new ServerConnections(address, url.startsWith("https:") ? Tls.systemContext() : null, CONNECT_TIMEOUT);
        String root = address.getRawPath().isEmpty() ? "/" : address.getRawPath();
        this.path = root + (address.getRawQuery() == null ? "?" : "?" + address.getRawQuery() + "&");
        this.headers = " HTTP/1.1\r\nHost: " + connections.host() + "\r\nUser-Agent: traceway\r\nAuthorization: Basic "
                + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8))
                + "\r\nAccept-Encoding: " + ENCODING + "\r\n";
        this.database = database;
        this.statements = new StatementSpans.Target("clickhouse", database);
        this.asyncInsertSettings = InsertStatement.settings(Env.get("CH_ASYNC_INSERT"), asyncInserts.enabled());
        this.maxRequests = asyncInsertSettings.isEmpty() ? MAX_REQUESTS : Math.max(MAX_REQUESTS, asyncInserts.connections());
        this.requests = new Semaphore(maxRequests);
    }

    public static ClickHouse of(DatabaseSettings.ClickHouse settings, AsyncInserts asyncInserts) {
        if (settings.urlIsDerived()) {
            Log.info("ClickHouse: using the HTTP interface at %s, derived from CLICKHOUSE_SERVER and CLICKHOUSE_TLS; "
                    + "set CLICKHOUSE_HTTP_URL to override", settings.url());
        }
        return new ClickHouse(settings.url(), settings.username(), settings.password(), settings.database(), asyncInserts);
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
            run(new Statement(bound, null, settings, REQUEST_TIMEOUT));
            return null;
        });
    }

    /** The rows as {@link #insert(InsertStatement, List, Duration)} takes them. {@code values} returns a row's values in column order. */
    public <T> InsertBlock encode(InsertStatement insert, List<T> rows, Function<T, Object[]> values) throws IOException {
        return insert.encode(tables.of(insert.table()), rows, values);
    }

    /** An empty block for rows of the insert that are written straight into its columns. */
    public NativeBlock block(InsertStatement insert) throws IOException {
        return new NativeBlock(insert, tables.of(insert.table()));
    }

    /**
     * Writes blocks of rows, all of them or none.
     *
     * @param limit how long it may take, null for as long as any statement
     */
    public void insert(InsertStatement insert, List<InsertBlock> blocks, Duration limit) throws IOException {
        Map<String, String> settings = insertSettings();
        Body rows = body(insert, blocks);
        traced(insert.text(), () -> {
            run(new Statement(insert.text() + " FORMAT Native", rows, settings, limit));
            return null;
        });
    }

    private Body body(InsertStatement insert, List<InsertBlock> blocks) throws IOException {
        Map<String, ColumnType> types = tables.of(insert.table());
        if (blocks.size() == 1 || !InsertBlock.canJoin(insert, types)) {
            return body(blocks.stream().map(block -> ByteBuffer.wrap(block.bytes())).toList());
        }
        InsertBlock.Joiner idle = joiners.poll();
        InsertBlock.Joiner joiner = idle == null ? new InsertBlock.Joiner() : idle;
        Body body = body(List.of(joiner.join(insert, types, blocks)));
        if (!joiner.isLarge()) {
            joiners.offer(joiner);
        }
        return body;
    }

    /** The content of a request; nothing of the blocks is needed any more. */
    private Body body(List<ByteBuffer> blocks) {
        boolean isCompressed = size(blocks) > COMPRESSED_FROM;
        return new Body(isCompressed ? compress(blocks) : ByteBuffer.wrap(join(blocks)), isCompressed);
    }

    /** An older server refuses a setting that it does not have. */
    private Map<String, String> insertSettings() throws IOException {
        Map<String, String> known = insertSettings;
        if (known == null) {
            known = new HashMap<>(asyncInsertSettings);
            for (Map.Entry<String, String> setting : InsertStatement.SETTINGS.entrySet()) {
                if (lookup("SELECT count() FROM system.settings WHERE name = ?", List.of(setting.getKey()), null,
                        rows -> rows.next() && rows.firstNumber() > 0)) {
                    known.put(setting.getKey(), setting.getValue());
                }
            }
            insertSettings = known;
        }
        return known;
    }

    private ByteBuffer compress(List<ByteBuffer> blocks) {
        return Lz4.isAvailable() ? Lz4.frame(blocks) : ByteBuffer.wrap(zstd(join(blocks)));
    }

    /** Setting up a compressor costs as much as compressing a small upload. */
    private byte[] zstd(byte[] data) {
        ZstdCompressCtx idle = compressors.poll();
        ZstdCompressCtx compressor = idle == null ? new ZstdCompressCtx().setLevel(1) : idle;
        try {
            return compressor.compress(data);
        } finally {
            if (!compressors.offer(compressor)) {
                compressor.close();
            }
        }
    }

    private static byte[] join(List<ByteBuffer> blocks) {
        ByteBuffer joined = ByteBuffer.allocate(Math.toIntExact(size(blocks)));
        blocks.forEach(joined::put);
        return joined.array();
    }

    private static long size(List<ByteBuffer> blocks) {
        return blocks.stream().mapToLong(ByteBuffer::remaining).sum();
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
                        rows.add(Json.MAPPER.readTree(line));
                    }
                }
            } catch (JacksonException e) {
                throw new IOException("reading a row", e);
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

    /** The first bytes of an array, up to its limit. */
    private record Body(ByteBuffer bytes, boolean isCompressed) {}

    /** @param rows of an insert, else null */
    private record Statement(String sql, Body rows, Map<String, String> settings, Duration limit) {}

    /** A read can be sent again when its connection turns out to be one the server had closed. */
    private InputStream select(Statement statement) throws IOException {
        try {
            return send(statement, true);
        } catch (ClickHouseException e) {
            boolean connectionDied = e.getCause() != null && !(e.getCause() instanceof SocketTimeoutException);
            if (!connectionDied || Thread.currentThread().isInterrupted()) {
                throw e;
            }
            return send(statement, false);
        }
    }

    /**
     * A statement without a result answers with nothing. A server whose settings report progress in the headers sends its
     * status before it is done; what went wrong after that is in the body of a 200, and nothing was stored.
     */
    private void run(Statement statement) throws IOException {
        byte[] answer;
        try (InputStream body = send(statement, false)) {
            answer = body.readNBytes(MAX_ANSWER);
        } catch (ClickHouseException e) {
            throw e;
        } catch (IOException e) {
            throw ClickHouseException.unavailable(e);
        }
        if (answer.length == 0) {
            return;
        }
        String text = new String(answer, StandardCharsets.UTF_8).trim();
        Matcher exception = EXCEPTION.matcher(text);
        if (exception.find()) {
            throw failure(Integer.valueOf(exception.group(1)), 200, text.substring(exception.start()));
        }
    }

    private InputStream send(Statement statement, boolean isRepeatable) throws IOException {
        ServerAnswer answer = exchange(statement, isRepeatable);
        InputStream body = switch (answer.encoding()) {
            case "lz4" -> Lz4.reader(answer);
            case "zstd" -> new ZstdInputStreamNoFinalizer(answer, RecyclingBufferPool.INSTANCE);
            default -> answer;
        };
        if (answer.status() / 100 == 2) {
            return body;
        }
        try (body) {
            Integer code = answer.exceptionCode().matches("\\d{1,9}") ? Integer.valueOf(answer.exceptionCode()) : null;
            throw failure(code, answer.status(), new String(body.readAllBytes(), StandardCharsets.UTF_8).trim());
        }
    }

    /** The first lines of a request, up to the number of bytes in its body. */
    private byte[] head(Statement statement, Duration limit) {
        long seconds = Math.clamp(limit.plusMillis(999).toSeconds(), 1, MAX_EXECUTION_SECONDS);
        if (statement.rows() != null) {
            return statement.limit() != null ? newHead(statement, seconds)
                    : (statement.rows().isCompressed() ? compressedInsertHeads : insertHeads).computeIfAbsent(statement.sql(),
                            _ -> newHead(statement, seconds));
        }
        if (statement.settings() != READ_SETTINGS) {
            return newHead(statement, seconds);
        }
        byte[] known = readHeads.get((int) seconds);
        if (known == null) {
            known = newHead(statement, seconds);
            readHeads.set((int) seconds, known);
        }
        return known;
    }

    /** The server answers once the whole result is there, so an error is a status and never the end of a result. */
    private byte[] newHead(Statement statement, long seconds) {
        Map<String, String> query = new LinkedHashMap<>();
        if (!database.isEmpty()) {
            query.put("database", database);
        }
        query.put("date_time_input_format", "best_effort");
        query.put("output_format_json_quote_64bit_integers", "0");
        query.put("session_timezone", "UTC");
        query.put("wait_end_of_query", "1");
        query.put("enable_http_compression", "1");
        // For every encoding, whatever its name says: the server's default makes LZ4 slower than zstd.
        query.put("http_zlib_compression_level", "1");
        if (statement.rows() != null || statement.settings().containsKey("readonly")) {
            query.put("max_execution_time", Long.toString(seconds));
        }
        query.putAll(statement.settings());
        if (statement.rows() != null) {
            query.put("query", statement.sql());
        }
        String settings = query.entrySet().stream()
                .map(setting -> encoded(setting.getKey()) + "=" + encoded(setting.getValue())).collect(Collectors.joining("&"));
        String encoding = statement.rows() != null && statement.rows().isCompressed() ? "Content-Encoding: " + ENCODING + "\r\n" : "";
        return ("POST " + path + settings + headers + encoding + "Content-Length: ").getBytes(StandardCharsets.ISO_8859_1);
    }

    private static String encoded(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8);
    }

    private ServerAnswer exchange(Statement statement, boolean isRepeatable) throws ClickHouseException {
        Duration limit = statement.limit() == null ? REQUEST_TIMEOUT : statement.limit();
        long deadline = System.nanoTime() + limit.toNanos();
        ByteBuffer body = statement.rows() == null ? ByteBuffer.wrap(statement.sql().getBytes(StandardCharsets.UTF_8))
                : statement.rows().bytes();
        byte[] head = head(statement, limit);
        try {
            if (!requests.tryAcquire(CONNECT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                throw ClickHouseException.unavailable("acquire conn timeout");
            }
            try {
                for (int attempt = 1; ; attempt++) {
                    try {
                        return connections.request(head, body.array(), body.limit(), deadline, isRepeatable);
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
            throw Thread.currentThread().isInterrupted() ? ClickHouseException.unavailable("interrupted")
                    : ClickHouseException.unavailable(e);
        }
    }

    private static ClickHouseException failure(Integer code, int status, String text) {
        boolean transientError = code == null ? Set.of(429, 502, 503, 504).contains(status)
                // One insert into too many partitions has the code of a table with too many parts, but no retry helps it.
                : TRANSIENT_CODES.contains(code) && !(code == 252 && text.contains("partitions for single INSERT block"));
        return new ClickHouseException(DriverErrors.clickHouse(code, text), code, transientError);
    }
}
