package com.tracewayapp.traceway.monitoring;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The table of Go's TestSummarize. */
class StatementSummaryTest {
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '^', nullValues = "-", value = {
            "select * from endpoints_v2 where id = ? | SELECT | endpoints_v2",
            "SELECT COUNT(*) AS count FROM (SELECT 1 FROM spans_v2) t | SELECT | spans_v2",
            "SELECT a FROM (SELECT * FROM (SELECT *, ROW_NUMBER() OVER (PARTITION BY id ORDER BY d) AS v FROM spans_v2 WHERE x = ?) ranked) t | SELECT | spans_v2",
            "SELECT n FROM (SELECT 1 AS n) t | SELECT | -",
            "SELECT name FROM items WHERE id IN (SELECT id FROM other) | SELECT | items",
            "WITH recent AS (SELECT * FROM logs) SELECT * FROM recent | SELECT | recent",
            "INSERT INTO \"spans_v2\" (a, b) VALUES (?, ?) | INSERT | spans_v2",
            "INSERT OR IGNORE INTO metric_registry VALUES (1) | INSERT | metric_registry",
            "UPDATE projects SET name = 'from x' WHERE id = $1 | UPDATE | projects",
            "UPDATE OR IGNORE projects SET a = 1 | UPDATE | projects",
            "DELETE FROM log_records WHERE timestamp < ? | DELETE | log_records",
            "SELECT 'FROM fake' AS label | SELECT | -",
            "OPTIMIZE TABLE traceway.spans_v2 FINAL | OPTIMIZE | traceway.spans_v2",
            "PRAGMA foreign_keys = ON | PRAGMA | -",
            "/* comment */ SELECT 1 FROM `metric_points` | SELECT | metric_points",
    })
    void summarizes(String query, String operation, String table) {
        assertEquals(new StatementSummary(operation, table == null ? "" : table), StatementSummary.of(query));
    }

    @Test
    void skipsLineCommentsAndNamesAnEmptyQuery() {
        assertEquals("SELECT metric_points", StatementSummary.of("-- comment\nSELECT 1 FROM metric_points").spanName());
        assertEquals("QUERY", StatementSummary.of("").spanName());
    }

    @Test
    void truncatesBetweenCharacters() {
        assertEquals("a", StatementSummary.truncate("aé", 2));
        assertEquals("aé", StatementSummary.truncate("aé", 3));
    }
}
