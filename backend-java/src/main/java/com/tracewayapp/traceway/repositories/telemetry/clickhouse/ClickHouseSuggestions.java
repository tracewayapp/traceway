package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.models.telemetry.search.FilterSuggestion;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import com.tracewayapp.traceway.repositories.telemetry.SuggestionSource;
import com.tracewayapp.traceway.repositories.telemetry.SuggestionSql;
import java.util.List;
import org.springframework.stereotype.Repository;

@Repository
@ClickHouseStorage
class ClickHouseSuggestions implements SuggestionSql {
    private final ClickHouseSql clickHouseSql;

    ClickHouseSuggestions(ClickHouseSql clickHouseSql) {
        this.clickHouseSql = clickHouseSql;
    }

    List<String> read(FilterSuggestion wanted, SuggestionSource source, Sql from) {
        return clickHouseSql.list(suggestions(wanted, source, from).add(ClickHouseSpanReads.TRACE_SETTINGS),
                row -> row.text("candidate"));
    }

    @Override
    public Sql attributeKeys(SuggestionSource.Attributes attributes, Sql from) {
        return Sql.of("SELECT arrayJoin(arrayMap(k -> concat('" + attributes.prefix() + "', k), mapKeys(" + attributes.column()
                + "))) AS candidate FROM ").add(from);
    }

    @Override
    public Sql attributeValues(SuggestionSource.Attributes attributes, String key, Sql from) {
        return Sql.of("SELECT attrs[?] AS candidate FROM (SELECT " + attributes.column() + " AS attrs FROM ", key).add(from)
                .add(") WHERE mapContains(attrs, ?)", key);
    }

    @Override
    public String textContains(String text) {
        return "positionCaseInsensitiveUTF8(" + text + ", ?) > 0";
    }
}
