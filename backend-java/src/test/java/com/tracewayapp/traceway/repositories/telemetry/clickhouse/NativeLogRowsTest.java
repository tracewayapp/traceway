package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.db.clickhouse.NativeBlock;
import com.tracewayapp.traceway.db.clickhouse.Partition;
import com.tracewayapp.traceway.db.clickhouse.TestTypes;
import com.tracewayapp.traceway.models.telemetry.LogRecord;
import com.tracewayapp.traceway.repositories.telemetry.LogRows;
import com.tracewayapp.traceway.repositories.telemetry.SpanTimes;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The blocks that rows are written into hold the same bytes as those made of {@link LogRecord}s. */
class NativeLogRowsTest {
    private static final UUID PROJECT = UUID.randomUUID();
    private static final long NOW = 1_790_000_000_000_000_000L;
    private static final Map<String, String> TYPES = Map.ofEntries(
            Map.entry("id", "UUID"), Map.entry("project_id", "UUID"), Map.entry("timestamp", "DateTime64(9)"),
            Map.entry("trace_id", "String"), Map.entry("span_id", "String"), Map.entry("trace_flags", "UInt8"),
            Map.entry("severity_text", "LowCardinality(String)"), Map.entry("severity_number", "UInt8"),
            Map.entry("service_name", "LowCardinality(String)"), Map.entry("body", "String"),
            Map.entry("resource_schema_url", "LowCardinality(String)"),
            Map.entry("resource_attributes", "Map(LowCardinality(String), String)"),
            Map.entry("scope_schema_url", "LowCardinality(String)"), Map.entry("scope_name", "String"),
            Map.entry("scope_version", "LowCardinality(String)"),
            Map.entry("scope_attributes", "Map(LowCardinality(String), String)"),
            Map.entry("log_attributes", "Map(LowCardinality(String), String)"));

    private final Random random = new Random(1);
    private final RandomTexts texts = new RandomTexts(random);
    private final NativeLogRows.Columns columns = new NativeLogRows.Columns(
            new NativeBlock(ClickHouseLogRecordRepository.INSERT, TestTypes.of(TYPES)));

    NativeLogRowsTest() throws NativeBlock.OtherTypeException {}

    private void compare(int scopes, int perScope, int differentKeys, long spread) {
        List<UUID> ids = new ArrayList<>();
        List<LogRecord> records = new ArrayList<>();
        columns.block().clear();
        NativeLogRows rows = new NativeLogRows(null, columns, PROJECT, () -> ids.get(records.size()));
        LogRows.Row row = new LogRows.Row();
        for (int i = 0; i < scopes; i++) {
            var scope = new LogRows.Scope(texts.text(5), texts.text(5), texts.map(20), texts.text(5), texts.text(5),
                    texts.text(5), texts.map(20));
            rows.in(scope);
            Map<String, String> attributes = Map.of();
            for (int j = random.nextInt(perScope + 1); j > 0; j--) {
                ids.add(UUID.randomUUID());
                if (random.nextBoolean()) {
                    Map<String, String> next = texts.map(differentKeys);
                    attributes = next == null ? Map.of() : next;
                }
                byte[] traceId = new byte[random.nextBoolean() ? 16 : 0];
                random.nextBytes(traceId);
                row.time = NOW - (long) (random.nextDouble() * spread);
                row.traceId.set(traceId, 0, traceId.length);
                row.spanId.set(traceId, 0, traceId.length / 2);
                row.traceFlags = random.nextInt(256);
                row.severityText.set(texts.text(300));
                row.severityNumber = random.nextInt(256);
                row.body.set(texts.text(10_000));
                texts.fill(row.attributes, attributes);
                rows.add(row);
                records.add(new LogRecord(ids.getLast(), PROJECT, SpanTimes.toInstant(row.time), HexFormat.of()
                        .formatHex(traceId),
                        HexFormat.of().formatHex(traceId, 0, traceId.length / 2), row.traceFlags, row.severityText.toString(),
                        row.severityNumber, scope.serviceName(), row.body.toString(), scope.resourceSchemaUrl(),
                        scope.resourceAttributes(), scope.scopeSchemaUrl(), scope.scopeName(), scope.scopeVersion(),
                        scope.scopeAttributes(), attributes));
            }
        }
        if (!records.isEmpty()) {
            assertArrayEquals(ClickHouseLogRecordRepository.INSERT.encode(TestTypes.of(TYPES), records,
                    ClickHouseLogRecordRepository::values).bytes(), rows.toInsertBlock().bytes());
        }
    }

    @Test
    void makesTheSameBlocks() {
        for (int i = 0; i < 300; i++) {
            compare(1 + random.nextInt(4), 1 + random.nextInt(40), 1 + random.nextInt(30), 86_400_000_000_000L * 3);
        }
        compare(2, 5000, 100_000, 1);
    }

    @Test
    void refusesTooManyPartitions() {
        assertThrows(Partition.TooManyPartitionsException.class, () -> compare(5, 5000, 10, 86_400_000_000_000L * 200));
        compare(1, 10, 10, 1);
    }
}
