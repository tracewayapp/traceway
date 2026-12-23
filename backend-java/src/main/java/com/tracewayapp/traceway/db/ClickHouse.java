package com.tracewayapp.traceway.db;

import com.fasterxml.jackson.databind.JsonNode;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.monitoring.StatementSpans;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * ClickHouse over its HTTP interface. The Go server speaks the native protocol on CLICKHOUSE_SERVER (port 9000);
 * this client derives the HTTP address from it ({@code http://host:8123} when CLICKHOUSE_TLS=false, else
 * {@code https://host:8443}) unless CLICKHOUSE_HTTP_URL names it.
 *
 * <p>Queries bind parameters with ClickHouse's own {@code {name:Type}} placeholders ({@link #query} with a params
 * map); results come back as JSONEachRow.
 */
public final class ClickHouse {
    /** ClickHouse error codes worth a retry (Go's transientClickHouseCodes); ingest answers them 503. */
    private static final Duration REQUEST_TIMEOUT = Duration.ofMinutes(5);
    public static final Set<Integer> TRANSIENT_CODES =
            Set.of(159, 160, 164, 202, 203, 209, 210, 236, 241, 242, 243, 252, 319, 394, 425, 999);

    private final HttpClient client;
    private final String url;
    private final String user;
    private final String password;
    private final String database;
    private final StatementSpans.Target statements;

    /** A failed statement. {@link #transient_()} marks errors ingest should answer with 503 + Retry-After. */
    public static final class ClickHouseException extends IOException {
        private final Integer code;
        private final boolean transientError;

        public ClickHouseException(String message, Integer code, boolean transientError) {
            super(message);
            this.code = code;
            this.transientError = transientError;
        }

        public Integer code() {
            return code;
        }

        public boolean transient_() {
            return transientError;
        }
    }

    public ClickHouse(String url, String user, String password, String database) {
        this.client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_1_1)
                .build();
        this.url = url;
        this.user = user;
        this.password = password;
        this.database = database;
        this.statements = new StatementSpans.Target("clickhouse", database);
    }

    public static ClickHouse fromConfig(Config cfg) {
        String explicit = com.tracewayapp.traceway.config.Env.get("CLICKHOUSE_HTTP_URL");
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

    public String database() {
        return database;
    }

    /** Runs a statement that returns nothing (DDL, INSERT ... VALUES, ALTER). */
    public void exec(String sql) throws IOException {
        send(sql, Map.of(), null, Map.of(), REQUEST_TIMEOUT);
    }

    /** Runs a statement with {@code {name:Type}} parameters. */
    public void exec(String sql, Map<String, Object> params) throws IOException {
        send(sql, params, null, Map.of(), REQUEST_TIMEOUT);
    }

    /** INSERT with a JSONEachRow body: {@code INSERT INTO t FORMAT JSONEachRow}. */
    public void insertJsonRows(String table, List<?> rows, Map<String, String> settings) throws IOException {
        StringBuilder body = new StringBuilder();
        for (Object row : rows) {
            body.append(GoJson.MAPPER_NO_HTML_ESCAPE.writeValueAsString(row)).append('\n');
        }
        send("INSERT INTO " + table + " FORMAT JSONEachRow", Map.of(), body.toString().getBytes(StandardCharsets.UTF_8), settings, REQUEST_TIMEOUT);
    }

    /** A SELECT; each row is a JSON object (JSONEachRow). */
    public List<JsonNode> query(String sql, Map<String, Object> params) throws IOException {
        return query(sql, params, REQUEST_TIMEOUT);
    }

    public List<JsonNode> query(String sql, Map<String, Object> params, Duration timeout) throws IOException {
        String text = new String(send(sql + " FORMAT JSONEachRow", params, null, Map.of(), timeout), StandardCharsets.UTF_8);
        List<JsonNode> rows = new ArrayList<>();
        for (String line : text.split("\n")) {
            if (!line.isBlank()) {
                rows.add(GoJson.MAPPER.readTree(line));
            }
        }
        return rows;
    }

    public List<JsonNode> query(String sql) throws IOException {
        return query(sql, Map.of());
    }

    private byte[] send(String sql, Map<String, Object> params, byte[] data, Map<String, String> settings, Duration timeout)
            throws IOException {
        StatementSpans.Execution execution = statements.start(sql);
        try {
            byte[] answer = request(sql, params, data, settings, timeout);
            execution.executed(null);
            return answer;
        } catch (IOException | RuntimeException e) {
            execution.executed(e);
            throw e;
        }
    }

    private byte[] request(String sql, Map<String, Object> params, byte[] data, Map<String, String> settings, Duration timeout)
            throws IOException {
        Map<String, String> q = new LinkedHashMap<>();
        q.put("database", database);
        q.put("date_time_input_format", "best_effort");
        q.put("output_format_json_quote_64bit_integers", "0");
        q.put("session_timezone", "UTC");
        q.put("wait_end_of_query", "1");
        q.putAll(settings);
        params.forEach((k, v) -> q.put("param_" + k, String.valueOf(v)));
        byte[] body = data;
        if (data != null) {
            q.put("query", sql);
        } else {
            body = sql.getBytes(StandardCharsets.UTF_8);
        }
        StringBuilder target = new StringBuilder(url).append(url.contains("?") ? "&" : "/?");
        boolean first = true;
        for (var e : q.entrySet()) {
            if (!first) {
                target.append('&');
            }
            first = false;
            target.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8)).append('=')
                    .append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
        }
        HttpRequest request = HttpRequest.newBuilder(URI.create(target.toString()))
                .timeout(timeout)
                .header("Authorization", "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8)))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        HttpResponse<byte[]> response;
        try {
            response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ClickHouseException("clickhouse unavailable: interrupted", null, true);
        } catch (IOException e) {
            throw new ClickHouseException("clickhouse unavailable: " + e.getMessage(), null, true);
        }
        if (response.statusCode() / 100 != 2) {
            String raw = new String(response.body(), StandardCharsets.UTF_8).trim();
            Integer code = response.headers().firstValue("X-ClickHouse-Exception-Code").map(s -> {
                try {
                    return Integer.parseInt(s.trim());
                } catch (NumberFormatException e) {
                    return null;
                }
            }).orElse(null);
            boolean transientError = (code != null && TRANSIENT_CODES.contains(code)
                    && !(code == 252 && raw.contains("partitions for single INSERT block")))
                    || (code == null && Set.of(429, 502, 503, 504).contains(response.statusCode()));
            throw new ClickHouseException(DriverErrors.clickHouse(code, raw), code, transientError);
        }
        return response.body();
    }
}
