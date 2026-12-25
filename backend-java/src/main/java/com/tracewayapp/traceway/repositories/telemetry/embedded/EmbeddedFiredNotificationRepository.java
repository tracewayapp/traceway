package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.config.EmbeddedStorage;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Dialect;
import com.tracewayapp.traceway.db.Like;
import com.tracewayapp.traceway.models.notifications.FiredNotification;
import com.tracewayapp.traceway.models.notifications.NotificationHistoryEntry;
import com.tracewayapp.traceway.repositories.telemetry.FiredNotificationRepository;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.core.simple.JdbcClient.StatementSpec;
import org.springframework.stereotype.Repository;

@Repository
@EmbeddedStorage
public class EmbeddedFiredNotificationRepository implements FiredNotificationRepository {
    private static final TableRows<FiredNotification> ROWS = new TableRows<>("fired_notifications", """
            project_id, rule_id, rule_type, rule_name, channel_type, channel_name, severity, subject, body, status, \
            error_message, endpoint, url, fired_at""", n -> new Object[] {
                n.projectId(), n.ruleId(), n.ruleType(), n.ruleName(), n.channelType(), n.channelName(), n.severity(),
                n.subject(), n.body(), n.status(), n.errorMsg(), n.endpoint(), n.url(), n.firedAt()});
    private static final String MATCHES = "LOWER(rule_name) LIKE %1$s" + Like.ESCAPE + " OR LOWER(channel_name) LIKE %1$s"
            + Like.ESCAPE + " OR LOWER(subject) LIKE %1$s" + Like.ESCAPE;

    private final JdbcClient jdbc;
    private final Db db;
    private final EmbeddedAlertReads embeddedAlertReads;
    private final RowWriter writer;

    EmbeddedFiredNotificationRepository(@Qualifier("telemetry") JdbcClient jdbc, Db db, EmbeddedAlertReads embeddedAlertReads, RowWriter writer) {
        this.jdbc = jdbc;
        this.db = db;
        this.embeddedAlertReads = embeddedAlertReads;
        this.writer = writer;
    }

    @Override
    public void insert(FiredNotification n) {
        writer.writeAll(ROWS, List.of(n));
    }

    @Override
    public History findByProject(UUID projectId, int page, int pageSize, String search, Instant from, Instant to) {
        StringBuilder where = new StringBuilder("WHERE project_id = :project_id");
        Map<String, Object> args = new HashMap<>();
        args.put("project_id", projectId.toString());
        if (!search.isEmpty() && db.telemetry().dialect() == Dialect.DUCKDB) {
            where.append(" AND (").append(MATCHES.formatted("LOWER(:search)")).append(')');
            args.put("search", like(search));
        } else if (!search.isEmpty()) {
            where.append(" AND (").append(MATCHES.formatted(":lower"));
            args.put("lower", like(lower(search)));
            // SQLite folds ASCII only, so the original spelling is searched too: Écart and écart both match ÉCART.
            if (search.codePoints().anyMatch(r -> r > 127 && Character.toLowerCase(r) != r)) {
                where.append(" OR ").append(MATCHES.formatted(":original"));
                args.put("original", like(search));
            }
            where.append(')');
        }
        if (from != null) {
            where.append(" AND fired_at >= :from");
            args.put("from", embeddedAlertReads.bound(from));
        }
        if (to != null) {
            where.append(" AND fired_at <= :to");
            args.put("to", embeddedAlertReads.bound(to));
        }
        long total = bind(jdbc.sql("SELECT COUNT(*) FROM fired_notifications " + where), args).query(Long.class).single();
        List<NotificationHistoryEntry> items = bind(jdbc.sql("SELECT rule_id, rule_type, rule_name, channel_type,"
                + " channel_name, severity, subject, body, status, error_message, url, fired_at AS created_at"
                + " FROM fired_notifications " + where + " ORDER BY fired_at DESC LIMIT :limit OFFSET :offset"), args)
                .param("limit", pageSize).param("offset", (page - 1L) * pageSize).query(NotificationHistoryEntry.class).list();
        return new History(items, total);
    }

    private static StatementSpec bind(StatementSpec q, Map<String, Object> args) {
        args.forEach(q::param);
        return q;
    }

    private static String lower(String s) {
        return s.codePoints().map(Character::toLowerCase)
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString();
    }

    private static String like(String s) {
        return "%" + Like.escape(s) + "%";
    }

    @Override
    public Map<Integer, Instant> findLastFiredPerRule() {
        record Last(int ruleId, Instant firedAt) {}
        Map<Integer, Instant> out = new HashMap<>();
        jdbc.sql("SELECT rule_id, MAX(fired_at) AS fired_at FROM fired_notifications"
                + " WHERE status = 'sent' GROUP BY rule_id").query(Last.class).list().forEach(l -> out.put(l.ruleId, l.firedAt));
        return out;
    }
}
