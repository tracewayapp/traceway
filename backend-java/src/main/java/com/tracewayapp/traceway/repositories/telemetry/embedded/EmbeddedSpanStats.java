package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.EmbeddedStorage;
import com.tracewayapp.traceway.repositories.telemetry.SpanStats;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Repository;

@Repository
@EmbeddedStorage
public class EmbeddedSpanStats implements SpanStats {
    private final EmbeddedSql embeddedSql;
    private final EmbeddedDialect dialect;

    public EmbeddedSpanStats(EmbeddedSql embeddedSql, EmbeddedDialect dialect) {
        this.embeddedSql = embeddedSql;
        this.dialect = dialect;
    }

    @Override
    public <T> List<T> list(Sql sql, Mapper<T> mapper) {
        return embeddedSql.list(sql, mapper::map);
    }

    @Override
    public Sql inTraces(Collection<UUID> projects, Collection<String> traceIds) {
        return dialect.inTraces(projects, traceIds);
    }

    @Override
    public String start() {
        return dialect.spanStart();
    }

    @Override
    public String end() {
        return dialect.spanEnd();
    }

    @Override
    public String attribute() {
        return dialect.entry("span_attributes");
    }

    @Override
    public String textContains(String text) {
        return dialect.textContains(text);
    }

    @Override
    public int serviceMapBudget() {
        return dialect.serviceMapBudget(SpanStats.super.serviceMapBudget());
    }
}
