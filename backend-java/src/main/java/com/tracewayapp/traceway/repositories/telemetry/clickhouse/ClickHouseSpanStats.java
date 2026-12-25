package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.repositories.telemetry.SpanStats;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import java.io.IOException;
import java.sql.SQLException;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Repository;

@Repository
@ClickHouseStorage
class ClickHouseSpanStats implements SpanStats {
    private final ClickHouseSql clickHouseSql;

    ClickHouseSpanStats(ClickHouseSql clickHouseSql) {
        this.clickHouseSql = clickHouseSql;
    }

    @Override
    public <T> List<T> list(Sql sql, Mapper<T> mapper) {
        return clickHouseSql.list(sql.add(ClickHouseSpanReads.SEARCH_SETTINGS), row -> {
            try {
                return mapper.map(row);
            } catch (SQLException e) {
                throw new IOException(e);
            }
        });
    }

    @Override
    public Sql inTraces(Collection<UUID> projects, Collection<String> traceIds) {
        return Sql.of("trace_id IN (?)", traceIds);
    }

    @Override
    public String start() {
        return "start_time_unix_nano";
    }

    @Override
    public String end() {
        return "end_time_unix_nano";
    }

    @Override
    public String attribute() {
        return "span_attributes[?]";
    }

    @Override
    public String textContains(String text) {
        return "positionCaseInsensitive(" + text + ", ?) > 0";
    }
}
