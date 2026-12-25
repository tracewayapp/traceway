-- Earlier releases kept cooldowns in memory, so rules cooling down during the upgrade would fire again.
INSERT INTO notification_rule_cooldowns (rule_id, token_key, last_fired_at)
SELECT r.id, '', MAX(o.created_at)
FROM notification_outbox o
JOIN notification_rules r ON r.id = o.rule_id
GROUP BY r.id
ON CONFLICT DO NOTHING
