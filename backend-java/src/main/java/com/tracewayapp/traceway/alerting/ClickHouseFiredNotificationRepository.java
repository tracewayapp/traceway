package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.alerting.AlertModels.FiredNotification;
import com.tracewayapp.traceway.alerting.AlertModels.NotificationHistoryEntry;
import com.tracewayapp.traceway.db.clickhouse.InsertStatement;
import com.tracewayapp.traceway.telemetry.read.ClickHouseConditions;
import com.tracewayapp.traceway.telemetry.read.ClickHouseSql;
import com.tracewayapp.traceway.telemetry.read.Sql;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Singleton
final class ClickHouseFiredNotificationRepository implements FiredNotificationRepository {
    private static final InsertStatement INSERT = InsertStatement.of("fired_notifications", """
            project_id, rule_id, rule_type, rule_name, channel_type, channel_name, severity, subject, body, status, error_message, \
            endpoint, url, fired_at""", null);

    private final ClickHouseSql clickHouseSql;

    @Inject
    ClickHouseFiredNotificationRepository(ClickHouseSql clickHouseSql) {
        this.clickHouseSql = clickHouseSql;
    }

    @Override
    public void insert(FiredNotification notification) {
        clickHouseSql.insert(INSERT, List.of(notification), n -> new Object[] {
            n.projectId(), n.ruleId(), n.ruleType(), n.ruleName(), n.channelType(), n.channelName(), n.severity(), n.subject(),
            n.body(), n.status(), n.errorMsg(), n.endpoint(), n.url(), n.firedAt(),
        });
    }

    @Override
    public History findByProject(UUID projectId, int page, int pageSize, String search, Instant from, Instant to) {
        String pattern = ClickHouseConditions.containing(search);
        Sql where = Sql.of(" FROM fired_notifications WHERE project_id = ?", projectId)
                .addIf(!search.isEmpty(), " AND (rule_name ILIKE ? OR channel_name ILIKE ? OR subject ILIKE ?)", pattern, pattern, pattern)
                .addIf(from != null, " AND fired_at >= ?", from).addIf(to != null, " AND fired_at <= ?", to);
        long total = clickHouseSql.number(Sql.of("SELECT count()").add(where));
        return new History(clickHouseSql.list(Sql.of("SELECT rule_id, rule_type, rule_name, channel_type, channel_name, severity,"
                + " subject, body, status, error_message, url, fired_at").add(where)
                .add(" ORDER BY fired_at DESC LIMIT ? OFFSET ?", pageSize, (page - 1L) * pageSize),
                row -> new NotificationHistoryEntry(row.integer("rule_id"), row.text("rule_type"), row.text("rule_name"),
                        row.text("channel_type"), row.text("channel_name"), row.text("severity"), row.text("subject"),
                        row.text("body"), row.text("status"), row.text("error_message"), row.text("url"), row.time("fired_at"))),
                total);
    }

    @Override
    public Map<Integer, Instant> findLastFiredPerRule() {
        Map<Integer, Instant> last = new HashMap<>();
        clickHouseSql.list(Sql.of("SELECT rule_id, max(fired_at) AS last_fired FROM fired_notifications WHERE status = 'sent'"
                + " GROUP BY rule_id"), row -> last.put(row.integer("rule_id"), row.time("last_fired")));
        return last;
    }
}
