package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.SqliteStorage;
import com.tracewayapp.traceway.db.SqlTimes;
import com.tracewayapp.traceway.db.Utf8Order;
import com.tracewayapp.traceway.models.telemetry.search.NameFilter;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.repositories.telemetry.Percentiles;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Adds up here what the requests come to: SQLite has to look every one of them up in the table, which takes most of the time, and
 * a statement for the groups and one for the percentiles would do it twice.
 */
@Component
@SqliteStorage
final class SqliteEndpointGroups implements EndpointGroups {
    private static final long MILLISECOND = 1_000_000;
    private static final long SATISFIED = 750 * MILLISECOND;
    private static final long TOLERATED = 1500 * MILLISECOND;

    private final EmbeddedSql sql;

    SqliteEndpointGroups(EmbeddedSql sql) {
        this.sql = sql;
    }

    private static final class Group {
        private final long offsetMs;
        private final Instant lastSeen;
        private long total;
        private long duration;
        private long serverErrors;
        private long clientErrors;
        private long satisfied;
        private long tolerating;
        private boolean isStream;
        private boolean hasRoot;
        private boolean hasNonRoot;
        private double[] durations = new double[64];
        private int measured;

        Group(long offsetMs, Instant lastSeen) {
            this.offsetMs = offsetMs;
            this.lastSeen = lastSeen;
        }

        void add(long duration, long status, boolean stream, boolean root) {
            total++;
            this.duration += duration;
            if (status >= 500) {
                serverErrors++;
            } else {
                clientErrors += status >= 400 ? 1 : 0;
                long late = duration - offsetMs * MILLISECOND;
                satisfied += late <= SATISFIED ? 1 : 0;
                tolerating += late > SATISFIED && late <= TOLERATED ? 1 : 0;
            }
            isStream |= stream;
            hasRoot |= root;
            hasNonRoot |= !root;
            if (!stream) {
                if (measured == durations.length) {
                    durations = Arrays.copyOf(durations, measured * 2);
                }
                durations[measured++] = duration;
            }
        }

        EndpointGroup of(String endpoint) {
            double[] sorted = Arrays.copyOf(durations, measured);
            Arrays.sort(sorted);
            return new EndpointGroup(endpoint, total, (double) duration / total, lastSeen, offsetMs, serverErrors, clientErrors,
                    satisfied, tolerating, total - satisfied - tolerating, isStream, hasRoot, hasNonRoot,
                    new double[] {Percentiles.of(sorted, 0.5), Percentiles.of(sorted, 0.95), Percentiles.of(sorted, 0.99)});
        }
    }

    @Override
    public List<EndpointGroup> read(Window window, NameFilter filter, boolean streams) {
        Map<String, Long> offsets = offsets(window.projectId());
        // The first request read of an endpoint is its latest. The index gives this order away.
        return sql.read(Sql.of("SELECT endpoint, duration, status_code, is_stream, is_root, recorded_at FROM endpoints_v2 WHERE ")
                .add(Sql.within(window)).addIf(!streams, " AND is_stream = 0").add(Conditions.name(filter, "", "endpoint"))
                .add(" ORDER BY recorded_at DESC"), rows -> {
                    Map<String, Group> groups = new HashMap<>();
                    while (rows.next()) {
                        String endpoint = rows.getString(1);
                        Group group = groups.get(endpoint);
                        if (group == null) {
                            group = new Group(offsets.getOrDefault(endpoint, 0L), SqlTimes.parse(rows.getString(6)));
                            groups.put(endpoint, group);
                        }
                        group.add(rows.getLong(2), rows.getLong(3), rows.getLong(4) != 0, rows.getLong(5) != 0);
                    }
                    return groups.entrySet().stream().sorted(Map.Entry.comparingByKey(Utf8Order::compare))
                            .map(group -> group.getValue().of(group.getKey())).toList();
                });
    }

    private Map<String, Long> offsets(UUID projectId) {
        return sql.read(Sql.of("SELECT endpoint, offset_ms FROM slow_endpoints WHERE project_id = ?", projectId), rows -> {
            Map<String, Long> offsets = new HashMap<>();
            while (rows.next()) {
                offsets.put(rows.getString(1), rows.getLong(2));
            }
            return offsets;
        });
    }
}
