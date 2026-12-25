package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.EmbeddedStorage;
import com.tracewayapp.traceway.db.Database;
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
@EmbeddedStorage
public class EmbeddedProfileReads implements ProfileReads {
    private static final Set<String> SORTABLE = Set.of("total_value", "sample_count", "profile_count", "last_seen");
    private static final Duration LABEL_DEADLINE = Duration.ofSeconds(10);
    private static final int MAX_STACKS = 50_000;
    private static final int MAX_DIMENSION_VALUES = 100;
    private static final int USUAL_SERIES = 8;
    private static final int MAX_SERIES = 20;
    private static final String LABEL_DIMENSION = "label:";

    private final EmbeddedSql embeddedSql;
    private final EmbeddedDialect dialect;

    public EmbeddedProfileReads(EmbeddedSql embeddedSql, EmbeddedDialect dialect) {
        this.embeddedSql = embeddedSql;
        this.dialect = dialect;
    }

    @Override
    public Page<ProfileGroup> grouped(Window window, String search, Page.Request page, SortOrder order) {
        Sql where = Sql.within(window).addIf(!search.isEmpty(), " AND instr(lower(service_name), lower(?)) > 0", search);
        long total = embeddedSql.number(Sql.of("SELECT COUNT(*) FROM (SELECT 1 FROM profiles WHERE ").add(where)
                .add(" GROUP BY service_name, profile_type) AS profile_groups"));
        ProfileSparklines sparklines = new ProfileSparklines(window);
        List<ProfileGroup> groups = embeddedSql.list(
                Sql.of("SELECT service_name, profile_type, MAX(unit) AS unit, MAX(is_gauge) AS is_gauge, COUNT(*) AS profile_count, SUM(sample_count) AS sample_count, SUM(total_value) AS total_value,"
                        + " MAX(recorded_at) AS last_seen FROM profiles WHERE ").add(where)
                .add(" GROUP BY service_name, profile_type ORDER BY " + order.column(SORTABLE, "total_value") + " "
                        + order.keyword() + " LIMIT ? OFFSET ?", page.size(), page.offset()),
                row -> new ProfileGroup(row.text("service_name"), row.text("profile_type"), row.text("unit"), row.flag("is_gauge"),
                        row.number("profile_count"), row.number("sample_count"), row.number("total_value"), row.time("last_seen"),
                        sparklines.of(row.text("service_name"), row.text("profile_type"))));
        if (!groups.isEmpty()) {
            fillSparklines(window, sparklines);
        }
        return new Page<>(groups, total);
    }

    private void fillSparklines(Window window, ProfileSparklines sparklines) {
        embeddedSql.list(Sql.of("SELECT service_name, profile_type, " + dialect.bucket("recorded_at", sparklines.bucketSeconds())
                + " AS bucket, CAST(SUM(total_value) AS DOUBLE) AS value FROM profiles WHERE ").add(Sql.within(window))
                .add(" GROUP BY service_name, profile_type, bucket"), row -> {
                    sparklines.add(row.text("service_name"), row.text("profile_type"), row.number("bucket"), row.decimal("value"));
                    return null;
                });
    }

    @Override
    public List<ProfileType> types(Window window, String service) {
        return embeddedSql.list(Sql.of("SELECT type, MAX(unit) AS unit, MAX(is_gauge) AS is_gauge FROM profiling_samples"
                        + " WHERE project_id = ? AND service_name = ? AND start_time >= ? AND start_time <= ?"
                        + " GROUP BY type ORDER BY type ASC", window.projectId(), service, window.from(), window.to()),
                        row -> new ProfileType(row.text("type"), row.text("unit"), row.flag("is_gauge")));
    }

    @Override
    public List<TimePoint> series(ProfileFilter selection, Buckets buckets) {
        return series(selection, buckets, Sql.of(""));
    }

    private List<TimePoint> series(ProfileFilter selection, Buckets buckets, Sql condition) {
        long seconds = buckets.seconds();
        List<TimePoint> points = embeddedSql.points(Sql.of("SELECT " + dialect
                .bucket("start_time", seconds) + " AS bucket, " + value(selection) + " AS value FROM profiling_samples WHERE ")
                .add(where(selection, "")).add(condition).add(" GROUP BY bucket ORDER BY bucket ASC"));
        if (!buckets.perSecond() || selection.gauge()) {
            return points;
        }
        return points.stream().map(point -> new TimePoint(point.timestamp(), point.value() / seconds)).toList();
    }

    private static String value(ProfileFilter selection) {
        return "CAST(" + (selection.gauge() ? "AVG" : "SUM") + "(value) AS DOUBLE)";
    }

    private static Sql where(ProfileRange range, String alias) {
        return Sql.of(alias + "project_id = ? AND " + alias + "type = ? AND " + alias + "service_name = ? AND " + alias
                        + "start_time >= ? AND " + alias + "start_time <= ?",
                range.window().projectId(), range.type(), range.service(), range.window().from(), range.window().to());
    }

    private Sql where(ProfileFilter selection, String alias) {
        Sql where = where(selection.range(), alias);
        new TreeMap<>(selection.labels()).forEach((key, value) ->
                where.add(" AND " + dialect.jsonText() + "(" + alias + "labels, ?) = ?", labelPath(key), value == null ? "" : value));
        return where.addIf(!selection.appVersion().isEmpty(), " AND " + alias + "app_version = ?", selection.appVersion())
                .addIf(!selection.serverName().isEmpty(), " AND " + alias + "server_name = ?", selection.serverName());
    }

    private static String labelPath(String key) {
        return "$.\"" + key + "\"";
    }

    @Override
    public List<ProfileSeries> breakdown(ProfileFilter selection, Buckets buckets, String dimension, int limit) {
        int count = limit <= 0 ? USUAL_SERIES : Math.min(limit, MAX_SERIES);
        List<String> keys = embeddedSql.list(Sql.of("SELECT ").add(dimension(dimension)).add(" AS k, " + value(selection)
                        + " AS total FROM profiling_samples WHERE ").add(where(selection, "")).add(" AND ").add(dimension(dimension))
                .add(" != '' GROUP BY k ORDER BY total DESC LIMIT ?", count), row -> row.textOrNull("k"));
        return keys.stream().map(key -> new ProfileSeries(key,
                series(selection, buckets, Sql.of(" AND ").add(dimension(dimension)).add(" = ?", key)))).toList();
    }

    private Sql dimension(String name) {
        if (name.equals("app_version") || name.equals("server_name")) {
            return Sql.of(name);
        }
        if (name.startsWith(LABEL_DIMENSION) && name.length() > LABEL_DIMENSION.length()) {
            return Sql.of(dialect.jsonText() + "(labels, ?)", labelPath(name.substring(LABEL_DIMENSION.length())));
        }
        throw new IllegalArgumentException("unsupported breakdown dimension: " + name);
    }

    @Override
    public ProfileDimensions dimensions(ProfileRange range) {
        return new ProfileDimensions(dimensionValues(range, "app_version"), dimensionValues(range, "server_name"));
    }

    private List<String> dimensionValues(ProfileRange range, String column) {
        return embeddedSql.list(Sql.of("SELECT DISTINCT " + column + " AS v FROM profiling_samples WHERE ").add(where(range, ""))
                .add(" AND " + column + " != '' ORDER BY v ASC LIMIT ?", MAX_DIMENSION_VALUES), row -> row.text("v"));
    }

    @Override
    public Map<String, List<String>> labels(ProfileRange range, List<String> keys) {
        return ReadDeadline.within(LABEL_DEADLINE, () -> {
            Map<String, List<String>> labels = new TreeMap<>();
            String label = dialect.jsonText() + "(labels, ?)";
            for (String key : keys) {
                // NULL != '' is not true either, so a sample without the label drops out.
                List<String> values = embeddedSql.list(
                        Sql.of("SELECT DISTINCT " + label + " AS v FROM profiling_samples WHERE ", labelPath(key))
                                .add(where(range, "")).add(" AND " + label + " != '' ORDER BY v ASC LIMIT ?", labelPath(key),
                                        MAX_LABEL_VALUES), row -> row.text("v"));
                if (!values.isEmpty()) {
                    labels.put(key, values);
                }
            }
            return labels;
        });
    }

    @Override
    public List<StackValue> stacks(ProfileFilter selection) {
        Sql query = new Sql();
        if (selection.gauge()) {
            query.add("WITH latest AS (SELECT " + dialect.latest("profile_id", "start_time", "pid") + " FROM profiling_samples WHERE ")
                    .add(where(selection, "")).add(" GROUP BY server_name) ");
        }
        return embeddedSql.list(query.add("SELECT st.stack AS stack, CAST(SUM(s.value) AS BIGINT) AS v FROM profiling_samples s ")
                .addIf(selection.gauge(), "JOIN latest l ON l.pid = s.profile_id ")
                .add("JOIN profiling_stacks st ON st.project_id = s.project_id AND st.service_name = s.service_name"
                        + " AND st.stack_hash = s.stack_hash WHERE ").add(where(selection, "s."))
                .add(" GROUP BY s.stack_hash, st.stack ORDER BY v DESC LIMIT ?", MAX_STACKS),
                row -> new StackValue(Database.stringList(row.text("stack")), row.number("v")));
    }
}
