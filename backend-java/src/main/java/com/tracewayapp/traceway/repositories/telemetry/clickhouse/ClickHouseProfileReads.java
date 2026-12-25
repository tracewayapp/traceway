package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.ProfileDimensions;
import com.tracewayapp.traceway.models.telemetry.ProfileGroup;
import com.tracewayapp.traceway.models.telemetry.ProfileSeries;
import com.tracewayapp.traceway.models.telemetry.ProfileType;
import com.tracewayapp.traceway.models.telemetry.TimePoint;
import com.tracewayapp.traceway.models.telemetry.search.ProfileFilter;
import com.tracewayapp.traceway.models.telemetry.search.ProfileRange;
import com.tracewayapp.traceway.models.telemetry.search.SortOrder;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.repositories.telemetry.ProfileReads;
import com.tracewayapp.traceway.repositories.telemetry.ProfileSparklines;
import com.tracewayapp.traceway.repositories.telemetry.ReadDeadline;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.springframework.stereotype.Repository;

@Repository
@ClickHouseStorage
public class ClickHouseProfileReads implements ProfileReads {
    private static final Set<String> SORTABLE = Set.of("total_value", "sample_count", "profile_count", "last_seen");
    private static final Duration LABEL_DEADLINE = Duration.ofSeconds(10);
    private static final int MAX_STACKS = 50_000;
    private static final int MAX_DIMENSION_VALUES = 100;
    private static final int USUAL_SERIES = 8;
    private static final int MAX_SERIES = 20;
    private static final String LABEL_DIMENSION = "label:";

    private final ClickHouseSql clickHouseSql;

    ClickHouseProfileReads(ClickHouseSql clickHouseSql) {
        this.clickHouseSql = clickHouseSql;
    }

    @Override
    public Page<ProfileGroup> grouped(Window window, String search, Page.Request page, SortOrder order) {
        Sql where = Sql.within(window).addIf(!search.isEmpty(), " AND positionCaseInsensitive(service_name, ?) > 0", search);
        long total = clickHouseSql.number(Sql.of("SELECT count() FROM (SELECT service_name, profile_type FROM profiles WHERE ")
                .add(where).add(" GROUP BY service_name, profile_type)"));
        ProfileSparklines sparklines = new ProfileSparklines(window);
        List<ProfileGroup> groups = clickHouseSql.listOrNull(Sql.of("""
                SELECT service_name, profile_type, any(unit) AS unit, max(is_gauge) AS is_gauge, count() AS profile_count,
                    sum(sample_count) AS sample_count, sum(total_value) AS total_value, max(recorded_at) AS last_seen
                FROM profiles WHERE\s""").add(where).add(" GROUP BY service_name, profile_type ORDER BY "
                        + order.column(SORTABLE, "total_value") + " " + order.keyword() + " LIMIT ? OFFSET ?", page.size(),
                        page.offset()), row -> new ProfileGroup(row.text("service_name"), row.text("profile_type"),
                        row.text("unit"), row.flag("is_gauge"), row.number("profile_count"), row.number("sample_count"),
                        row.number("total_value"), row.time("last_seen"), sparklines.of(row.text("service_name"), row.text("profile_type"))));
        if (groups != null) {
            clickHouseSql.list(Sql.of("SELECT service_name, profile_type, "
                    + ClickHouseConditions.epochBucket("recorded_at", sparklines.bucketSeconds())
                    + " AS bucket, toFloat64(sum(total_value)) AS measured FROM profiles WHERE ").add(Sql.within(window))
                    .add(" GROUP BY service_name, profile_type, bucket"), row -> {
                        sparklines.add(row.text("service_name"), row.text("profile_type"), row.number("bucket"),
                                row.decimal("measured"));
                        return null;
                    });
        }
        return new Page<>(groups, total);
    }

    @Override
    public List<ProfileType> types(Window window, String service) {
        return clickHouseSql.list(Sql.of("SELECT type, any(unit) AS unit, max(is_gauge) AS is_gauge FROM profiling_samples"
                + " WHERE project_id = ? AND service_name = ? AND start_time >= ? AND start_time <= ? GROUP BY type ORDER BY type ASC",
                window.projectId(), service, window.from(), window.to()),
                row -> new ProfileType(row.text("type"), row.text("unit"), row.flag("is_gauge")));
    }

    @Override
    public List<TimePoint> series(ProfileFilter selection, Buckets buckets) {
        return series(selection, buckets, Sql.of(""));
    }

    private List<TimePoint> series(ProfileFilter selection, Buckets buckets, Sql condition) {
        boolean perSecond = buckets.perSecond() && !selection.gauge();
        return clickHouseSql.list(Sql.of("SELECT toStartOfInterval(start_time, INTERVAL " + buckets.minutes()
                + " MINUTE) AS bucket, " + value(selection) + " AS measured FROM profiling_samples WHERE ").add(where(selection, ""))
                .add(condition).add(" GROUP BY bucket ORDER BY bucket ASC"), row -> new TimePoint(row.time("bucket"),
                perSecond ? row.decimal("measured") / buckets.seconds() : row.decimal("measured")));
    }

    private static String value(ProfileFilter selection) {
        return "toFloat64(" + (selection.gauge() ? "avg" : "sum") + "(value))";
    }

    private static Sql where(ProfileRange range, String alias) {
        return Sql.of(alias + "project_id = ? AND " + alias + "type = ? AND " + alias + "service_name = ? AND " + alias
                        + "start_time >= ? AND " + alias + "start_time <= ?",
                range.window().projectId(), range.type(), range.service(), range.window().from(), range.window().to());
    }

    private static Sql where(ProfileFilter selection, String alias) {
        Sql where = where(selection.range(), alias);
        new TreeMap<>(selection.labels()).forEach((key, value) ->
                where.add(" AND " + alias + "labels[?] = ?", key, value == null ? "" : value));
        return where.addIf(!selection.appVersion().isEmpty(), " AND " + alias + "app_version = ?", selection.appVersion())
                .addIf(!selection.serverName().isEmpty(), " AND " + alias + "server_name = ?", selection.serverName());
    }

    @Override
    public List<ProfileSeries> breakdown(ProfileFilter selection, Buckets buckets, String dimension, int limit) {
        int count = limit <= 0 ? USUAL_SERIES : Math.min(limit, MAX_SERIES);
        List<String> keys = clickHouseSql.list(Sql.of("SELECT ").add(dimension(dimension)).add(" AS k, " + value(selection)
                + " AS measured FROM profiling_samples WHERE ").add(where(selection, "")).add(" AND ").add(dimension(dimension))
                .add(" != '' GROUP BY k ORDER BY measured DESC LIMIT ?", count), row -> row.text("k"));
        return keys.stream().map(key -> new ProfileSeries(key,
                series(selection, buckets, Sql.of(" AND ").add(dimension(dimension)).add(" = ?", key)))).toList();
    }

    private static Sql dimension(String name) {
        if (name.equals("app_version") || name.equals("server_name")) {
            return Sql.of(name);
        }
        if (name.startsWith(LABEL_DIMENSION) && name.length() > LABEL_DIMENSION.length()) {
            return Sql.of("labels[?]", name.substring(LABEL_DIMENSION.length()));
        }
        throw new IllegalArgumentException("unsupported breakdown dimension: " + name);
    }

    @Override
    public ProfileDimensions dimensions(ProfileRange range) {
        return new ProfileDimensions(dimensionValues(range, "app_version"), dimensionValues(range, "server_name"));
    }

    private List<String> dimensionValues(ProfileRange range, String column) {
        return clickHouseSql.list(Sql.of("SELECT DISTINCT " + column + " AS v FROM profiling_samples WHERE ")
                .add(where(range, ""))
                .add(" AND " + column + " != '' ORDER BY v ASC LIMIT ?", MAX_DIMENSION_VALUES), row -> row.text("v"));
    }

    @Override
    public Map<String, List<String>> labels(ProfileRange range, List<String> keys) {
        return ReadDeadline.within(LABEL_DEADLINE, () -> {
            Map<String, List<String>> labels = new TreeMap<>();
            for (String key : keys) {
                List<String> values = clickHouseSql.list(Sql.of("SELECT DISTINCT labels[?] AS v FROM profiling_samples WHERE ",
                        key)
                        .add(where(range, "")).add(" AND labels[?] != '' ORDER BY v ASC LIMIT ?", key, MAX_LABEL_VALUES),
                        row -> row.text("v"));
                if (!values.isEmpty()) {
                    labels.put(key, values);
                }
            }
            return labels;
        });
    }

    @Override
    public List<StackValue> stacks(ProfileFilter selection) {
        ProfileRange range = selection.range();
        Sql query = Sql.of("");
        if (selection.gauge()) {
            query.add("WITH latest AS (SELECT argMax(profile_id, start_time) AS pid FROM profiling_samples WHERE ")
                    .add(where(selection, "")).add(" GROUP BY server_name) ");
        }
        // A stack is stored again whenever it is referenced, until the parts are merged, and would count once for every row.
        return clickHouseSql.list(query.add("SELECT st.stack AS stack, sum(s.value) AS v FROM profiling_samples s ")
                .addIf(selection.gauge(), "INNER JOIN latest l ON l.pid = s.profile_id ")
                .add("INNER JOIN (SELECT project_id, service_name, stack_hash, any(stack) AS stack FROM profiling_stacks"
                        + " WHERE project_id = ? AND service_name = ? GROUP BY project_id, service_name, stack_hash) st"
                        + " ON st.project_id = s.project_id AND st.service_name = s.service_name AND st.stack_hash = s.stack_hash"
                        + " WHERE ", range.window().projectId(), range.service()).add(where(selection, "s."))
                .add(" GROUP BY s.stack_hash, st.stack ORDER BY v DESC LIMIT ?", MAX_STACKS),
                row -> new StackValue(row.texts("stack"), row.number("v")));
    }
}
