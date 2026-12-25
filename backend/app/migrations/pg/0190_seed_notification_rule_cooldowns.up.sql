-- Earlier releases kept cooldowns in memory, so rules cooling down during the upgrade would fire again.
-- A rule on an escalation channel opens a page and has no outbox row.
INSERT INTO notification_rule_cooldowns (rule_id, token_key, last_fired_at)
SELECT r.id, '', MAX(fired.fired_at)
FROM (
    SELECT rule_id, created_at AS fired_at FROM notification_outbox
    UNION ALL
    SELECT rule_id, last_event_at AS fired_at FROM pages
) fired
JOIN notification_rules r ON r.id = fired.rule_id
GROUP BY r.id
ON CONFLICT DO NOTHING
