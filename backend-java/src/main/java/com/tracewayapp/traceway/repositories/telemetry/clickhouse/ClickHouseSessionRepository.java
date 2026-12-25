package com.tracewayapp.traceway.repositories.telemetry.clickhouse;

import com.tracewayapp.traceway.config.ClickHouseStorage;
import com.tracewayapp.traceway.db.clickhouse.InsertStatement;
import com.tracewayapp.traceway.db.clickhouse.Partition;
import com.tracewayapp.traceway.models.telemetry.SessionUpsert;
import com.tracewayapp.traceway.repositories.telemetry.SessionRepository;
import com.tracewayapp.traceway.repositories.telemetry.Sql;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Repository;

/** sessions, a ReplacingMergeTree where the row with the highest version is the one that counts. */
@Repository
@ClickHouseStorage
public class ClickHouseSessionRepository implements SessionRepository {
    private static final InsertStatement INSERT = InsertStatement.of("sessions", """
            id, project_id, started_at, ended_at, duration, client_ip, attributes, app_version, server_name, trace_id, \
            version""", Partition.daily("started_at"));
    /**
     * Ranks every row that records an end above every row that does not. An update without an end that loses a race with the
     * end of the session, because it looked for one before that insert landed, must not become the surviving row. A newer end
     * still wins over an older one, and a century keeps the two ranges apart for the table's lifetime.
     */
    private static final Duration END_VERSION_LEAD = Duration.ofDays(100 * 365);

    private final ClickHouseInserts clickHouseInserts;
    private final ClickHouseSql clickHouseSql;

    ClickHouseSessionRepository(ClickHouseInserts clickHouseInserts, ClickHouseSql clickHouseSql) {
        this.clickHouseInserts = clickHouseInserts;
        this.clickHouseSql = clickHouseSql;
    }

    /** The sorting key of the table within a project; the start is stored in whole seconds. */
    private record Key(UUID id, long started) {
        static Key of(SessionUpsert session) {
            return new Key(session.id(), session.startedAt().getEpochSecond());
        }
    }

    private record End(Instant at, long duration) {}

    @Override
    public void upsert(List<SessionUpsert> sessions) {
        if (sessions.isEmpty()) {
            return;
        }
        clickHouseInserts.insert(INSERT, withRecordedEnds(sessions), s -> {
            Instant version = s.endedAt() == null ? Instant.now() : Instant.now().plus(END_VERSION_LEAD);
            return new Object[] {
                s.id(), s.projectId(), s.startedAt(), s.endedAt(), s.duration(), s.clientIP(), s.attributes(), s.appVersion(),
                s.serverName(), s.traceId(), version,
            };
        });
    }

    /** Fills in the stored end where a session arrives without one, so a later snapshot of its attributes keeps it. */
    private List<SessionUpsert> withRecordedEnds(List<SessionUpsert> sessions) {
        Map<UUID, List<SessionUpsert>> open = sessions.stream().filter(session -> session.endedAt() == null)
                .collect(Collectors.groupingBy(SessionUpsert::projectId));
        if (open.isEmpty()) {
            return sessions;
        }
        Map<UUID, Map<Key, End>> ends = new HashMap<>();
        open.forEach((projectId, of) -> ends.put(projectId, recordedEnds(projectId, of)));
        List<SessionUpsert> filled = new ArrayList<>(sessions.size());
        for (SessionUpsert s : sessions) {
            End end = s.endedAt() == null ? ends.get(s.projectId()).get(Key.of(s)) : null;
            filled.add(end == null ? s : new SessionUpsert(s.id(), s.projectId(), s.startedAt(), end.at(), end.duration(),
                    s.clientIP(), s.attributes(), s.appVersion(), s.serverName(), s.traceId()));
        }
        return filled;
    }

    private Map<Key, End> recordedEnds(UUID projectId, List<SessionUpsert> sessions) {
        List<Instant> starts = sessions.stream().map(SessionUpsert::startedAt).toList();
        Map<Key, End> ends = new HashMap<>();
        clickHouseSql.list(Sql.of("""
                        SELECT id, started_at, argMax(assumeNotNull(ended_at), version) AS end, argMax(duration, version) AS length
                        FROM sessions WHERE project_id = ? AND started_at >= ? AND started_at <= ? AND id IN (?)
                        AND ended_at IS NOT NULL GROUP BY id, started_at""",
                projectId, Collections.min(starts).truncatedTo(ChronoUnit.SECONDS), Collections.max(starts),
                sessions.stream().map(SessionUpsert::id).toList()), row ->
                ends.put(new Key(row.uuid("id"), row.time("started_at").getEpochSecond()),
                        new End(row.time("end"), row.number("length"))));
        return ends;
    }
}
