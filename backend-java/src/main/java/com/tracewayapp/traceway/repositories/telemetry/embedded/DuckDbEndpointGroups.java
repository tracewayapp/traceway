package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.DuckDbStorage;
import com.tracewayapp.traceway.models.telemetry.search.NameFilter;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.repositories.telemetry.Row;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import java.sql.SQLException;
import java.util.List;
import org.springframework.stereotype.Component;

@Component
@DuckDbStorage
final class DuckDbEndpointGroups implements EndpointGroups {
    private static final String GROUPS = """
            SELECT e.endpoint, COUNT(*) AS total, AVG(e.duration) AS avg_duration, MAX(e.recorded_at) AS last_seen,
                COALESCE(s.offset_ms, 0) AS offset_ms,
                SUM(CASE WHEN e.status_code >= 500 THEN 1 ELSE 0 END) AS server_errors,
                SUM(CASE WHEN e.status_code >= 400 AND e.status_code < 500 THEN 1 ELSE 0 END) AS client_errors,
                SUM(CASE WHEN e.duration <= (750000000 + COALESCE(s.offset_ms, 0) * 1000000) AND e.status_code < 500
                    THEN 1 ELSE 0 END) AS satisfied,
                SUM(CASE WHEN e.duration > (750000000 + COALESCE(s.offset_ms, 0) * 1000000)
                    AND e.duration <= (1500000000 + COALESCE(s.offset_ms, 0) * 1000000) AND e.status_code < 500
                    THEN 1 ELSE 0 END) AS tolerating,
                SUM(CASE WHEN e.duration > (1500000000 + COALESCE(s.offset_ms, 0) * 1000000) OR e.status_code >= 500
                    THEN 1 ELSE 0 END) AS bad,
                MAX(e.is_stream) AS is_stream, MAX(e.is_root) AS has_root,
                MAX(CASE WHEN e.is_root = 0 THEN 1 ELSE 0 END) AS has_non_root,
                quantile_cont(e.duration, [0.5, 0.95, 0.99]) FILTER (WHERE e.is_stream = 0) AS percentiles
            FROM endpoints_v2 e
            LEFT JOIN slow_endpoints s ON e.endpoint = s.endpoint AND e.project_id = s.project_id
            WHERE e.project_id = ? AND e.recorded_at >= ? AND e.recorded_at <= ?""";

    private final EmbeddedSql sql;

    DuckDbEndpointGroups(EmbeddedSql sql) {
        this.sql = sql;
    }

    @Override
    public List<EndpointGroup> read(Window window, NameFilter filter, boolean streams) {
        return sql.list(Sql.of(GROUPS, window.projectId(), window.from(), window.to()).addIf(!streams, " AND e.is_stream = 0")
                .add(Conditions.name(filter, "e.", "endpoint")).add(" GROUP BY e.endpoint, s.offset_ms"), DuckDbEndpointGroups::group);
    }

    private static EndpointGroup group(Row row) throws SQLException {
        return new EndpointGroup(row.text("endpoint"), row.number("total"), row.decimal("avg_duration"), row.time("last_seen"),
                row.number("offset_ms"), row.number("server_errors"), row.number("client_errors"), row.number("satisfied"),
                row.number("tolerating"), row.number("bad"), row.flag("is_stream"), row.flag("has_root"),
                row.flag("has_non_root"), row.isNull("percentiles") ? new double[3] : row.decimals("percentiles"));
    }
}
