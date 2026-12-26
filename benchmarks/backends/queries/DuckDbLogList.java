import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

/**
 * The log list on DuckDB in one scan (COUNT(*) OVER ()), as Go and Java do it, against a count and a page of its own.
 *
 * <pre>java -cp duckdb_jdbc-2.0.1.0.jar queries/DuckDbLogList.java</pre>
 */
class DuckDbLogList {
    private static final String COLUMNS = """
            id, project_id, timestamp, trace_id, span_id, trace_flags, severity_text, severity_number, service_name, body,
            resource_attributes, scope_name, scope_attributes, log_attributes""";
    private static final String ROWS = """
            CREATE TABLE log_records AS SELECT uuid()::VARCHAR AS id, 'p' || (i % 3) AS project_id,
              TIMESTAMP '2026-12-25 00:00:00' + to_milliseconds(i * 40) AS timestamp, md5(i::VARCHAR) AS trace_id,
              substr(md5(i::VARCHAR), 1, 16) AS span_id, 1 AS trace_flags,
              ['INFO', 'INFO', 'INFO', 'WARN', 'ERROR'][1 + i % 5] AS severity_text, [9, 9, 9, 13, 17][1 + i % 5] AS severity_number,
              'svc-' || (i % 7) AS service_name,
              'request ' || i || ' finished for customer ' || (hash(i) % 100000) || ' in ' || (i % 900) || ' ms at handler checkout' AS body,
              '{"host.name":"h' || (i % 20) || '","k8s.pod.name":"pod-' || (i % 50) || '"}' AS resource_attributes,
              'app' AS scope_name, '{}' AS scope_attributes,
              '{"http.route":"/a/' || (i % 30) || '","user.id":"' || (hash(i) % 100000) || '"}' AS log_attributes
            FROM range(1500000) t(i)""";
    private static final int RUNS = 15;

    public static void main(String[] args) throws SQLException {
        var settings = new Properties();
        settings.put("threads", "2");
        settings.put("memory_limit", "1GB");
        settings.put("preserve_insertion_order", "false");
        try (var connection = DriverManager.getConnection("jdbc:duckdb:", settings); var statement = connection.createStatement()) {
            statement.execute(ROWS);
            filters().forEach((name, filter) -> {
                var where = " FROM log_records WHERE project_id = 'p1' AND timestamp >= TIMESTAMP '2026-12-25'" + filter;
                var page = " ORDER BY timestamp DESC, id LIMIT 50";
                var oneScan = median(connection, "SELECT " + COLUMNS + ", COUNT(*) OVER () AS total" + where + page);
                var countAndPage = median(connection, "SELECT COUNT(*)" + where, "SELECT " + COLUMNS + where + page);
                System.out.printf("%-32s one scan %7.1f ms   count and page %7.1f ms%n", name, oneScan, countAndPage);
            });
        }
    }

    private static Map<String, String> filters() {
        var filters = new LinkedHashMap<String, String>();
        filters.put("no filter, 500,000 rows", "");
        filters.put("errors only, 100,000 rows", " AND severity_number >= 17");
        filters.put("one service, 71,000 rows", " AND service_name = 'svc-3'");
        filters.put("text every row has", " AND body ILIKE '%checkout%'");
        filters.put("text about five rows have", " AND body ILIKE '%customer 777 %'");
        filters.put("text no row has", " AND body ILIKE '%nothing like it%'");
        filters.put("one attribute, 17,000 rows", " AND json_extract_string(log_attributes, '$.\"http.route\"') = '/a/4'");
        return filters;
    }

    private static double median(Connection connection, String... queries) {
        var times = new double[RUNS];
        for (var run = 0; run < RUNS; run++) {
            var started = System.nanoTime();
            for (var query : queries) {
                readAll(connection, query);
            }
            times[run] = (System.nanoTime() - started) / 1e6;
        }
        Arrays.sort(times);
        return times[RUNS / 2];
    }

    private static void readAll(Connection connection, String query) {
        try (var statement = connection.createStatement(); var rows = statement.executeQuery(query)) {
            var columns = rows.getMetaData().getColumnCount();
            while (rows.next()) {
                for (var column = 1; column <= columns; column++) {
                    rows.getObject(column);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }
}
