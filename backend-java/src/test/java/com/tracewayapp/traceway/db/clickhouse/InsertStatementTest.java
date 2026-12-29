package com.tracewayapp.traceway.db.clickhouse;

import com.tracewayapp.traceway.db.clickhouse.Partition.TooManyPartitionsException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class InsertStatementTest {
    private static final OffsetDateTime FIRST = OffsetDateTime.of(2026, 1, 1, 12, 0, 0, 0, ZoneOffset.UTC);
    private static final Map<String, ColumnType> TYPES =
            Map.of("name", ColumnType.of("String"), "recorded_at", ColumnType.of("DateTime64(3, 'UTC')"));

    private static InsertBlock encode(Partition partition, List<Instant> times) {
        return InsertStatement.of("t", "name, recorded_at", partition).encode(TYPES, times, time -> new Object[] {"", time});
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anInsertHoldsAsManyPartitionsAsClickHouseTakes(boolean monthly) {
        Partition partition = new Partition("recorded_at", monthly);
        List<Instant> times = new ArrayList<>(IntStream.range(0, Partition.MAX_PER_INSERT)
                .mapToObj(i -> (monthly ? FIRST.plusMonths(i) : FIRST.plusDays(i)).toInstant()).toList());
        times.addAll(times.stream().map(time -> time.plusSeconds(3600)).toList());
        assertDoesNotThrow(() -> encode(partition, times), "more rows of a partition never count again");
        times.add((monthly ? FIRST.plusMonths(Partition.MAX_PER_INSERT) : FIRST.plusDays(Partition.MAX_PER_INSERT)).toInstant());
        assertThrows(TooManyPartitionsException.class, () -> encode(partition, times));
    }

    @Test
    void aBlockNamesItsColumnsAndTheirTypes() {
        byte[] block = InsertStatement.of("t", "name, count", null).encode(
                Map.of("name", ColumnType.of("String"), "count", ColumnType.of("SimpleAggregateFunction(sum, UInt8)")),
                List.of("a", "bc"), text -> new Object[] {text, text.length()}).bytes();
        assertEquals("\2\2" + "\4name\6String\1a\2bc" + "\5count\5UInt8\1\2", new String(block, StandardCharsets.US_ASCII));
    }

    @Test
    void refusesAPartitionColumnTheInsertDoesNotHave() {
        var refused = assertThrows(IllegalArgumentException.class,
                () -> InsertStatement.of("t", "name, recorded_at", Partition.daily("started_at")));
        assertEquals("chdb: partition column \"started_at\" is not in the insert", refused.getMessage());
    }

    @Test
    void onlyATrueValueTurnsAsyncInsertsOn() {
        assertEquals(Map.of(), InsertStatement.settings("", false));
        assertEquals(Map.of(), InsertStatement.settings("0", true));
        assertEquals("1", InsertStatement.settings("", true).get("async_insert"));
        assertEquals("1", InsertStatement.settings("true", false).get("wait_for_async_insert"));
        assertEquals("0", InsertStatement.settings("1", false).get("throw_on_max_partitions_per_insert_block"));
    }
}
