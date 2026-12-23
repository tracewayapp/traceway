package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.alerting.AlertModels.FiredNotification;
import com.tracewayapp.traceway.alerting.AlertModels.NotificationHistoryEntry;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Like;
import com.tracewayapp.traceway.json.GoJson;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jdbi.v3.core.statement.Query;

final class SqliteFiredNotificationRepository implements FiredNotificationRepository {
    private static final String MATCHES = "LOWER(rule_name) LIKE :%1$s" + Like.ESCAPE + " OR LOWER(channel_name) LIKE :%1$s"
            + Like.ESCAPE + " OR LOWER(subject) LIKE :%1$s" + Like.ESCAPE;

    @Override
    public void insert(FiredNotification n) {
        Db.telemetry().useHandle(h -> h.createUpdate("INSERT INTO fired_notifications (project_id, rule_id, rule_type,"
                        + " rule_name, channel_type, channel_name, severity, subject, body, status, error_message, endpoint, url,"
                        + " fired_at) VALUES (:project_id, :rule_id, :rule_type, :rule_name, :channel_type, :channel_name, :severity,"
                        + " :subject, :body, :status, :error_message, :endpoint, :url, :fired_at)")
                .bind("project_id", n.projectId()).bind("rule_id", n.ruleId()).bind("rule_type", n.ruleType())
                .bind("rule_name", n.ruleName()).bind("channel_type", n.channelType()).bind("channel_name", n.channelName())
                .bind("severity", n.severity()).bind("subject", n.subject()).bind("body", n.body()).bind("status", n.status())
                .bind("error_message", n.errorMsg()).bind("endpoint", n.endpoint()).bind("url", n.url())
                .bind("fired_at", n.firedAt()).execute());
    }

    @Override
    public History findByProject(UUID projectId, int page, int pageSize, String search, Instant from, Instant to) {
        StringBuilder where = new StringBuilder("WHERE project_id = :project_id");
        Map<String, Object> args = new HashMap<>();
        args.put("project_id", projectId.toString());
        if (!search.isEmpty()) {
            where.append(" AND (").append(MATCHES.formatted("lower"));
            args.put("lower", like(lower(search)));
            // SQLite folds ASCII only, so the original spelling is searched too: Écart and écart both match ÉCART.
            if (search.codePoints().anyMatch(r -> r > 127 && Character.toLowerCase(r) != r)) {
                where.append(" OR ").append(MATCHES.formatted("original"));
                args.put("original", like(search));
            }
            where.append(')');
        }
        if (from != null) {
            where.append(" AND fired_at >= :from");
            args.put("from", GoJson.formatTime(from));
        }
        if (to != null) {
            where.append(" AND fired_at <= :to");
            args.put("to", GoJson.formatTime(to));
        }
        return Db.telemetry().withHandle(h -> {
            long total = bind(h.createQuery("SELECT COUNT(*) FROM fired_notifications " + where), args).mapTo(Long.class).one();
            List<NotificationHistoryEntry> items = bind(h.createQuery("SELECT rule_id, rule_type, rule_name, channel_type,"
                    + " channel_name, severity, subject, body, status, error_message, url, fired_at AS created_at"
                    + " FROM fired_notifications " + where + " ORDER BY fired_at DESC LIMIT :limit OFFSET :offset"), args)
                    .bind("limit", pageSize).bind("offset", (page - 1L) * pageSize).mapTo(NotificationHistoryEntry.class).list();
            return new History(items, total);
        });
    }

    private static Query bind(Query q, Map<String, Object> args) {
        args.forEach(q::bind);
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
        Db.telemetry().useHandle(h -> h.createQuery("SELECT rule_id, MAX(fired_at) AS fired_at FROM fired_notifications"
                + " WHERE status = 'sent' GROUP BY rule_id").mapTo(Last.class).forEach(l -> out.put(l.ruleId, l.firedAt)));
        return out;
    }
}
