CREATE TABLE IF NOT EXISTS notification_rule_cooldowns (
    id SERIAL PRIMARY KEY,
    rule_id INT NOT NULL REFERENCES notification_rules(id) ON DELETE CASCADE,
    dedup_key VARCHAR(300) NOT NULL,
    last_fired_at TIMESTAMPTZ NOT NULL,
    UNIQUE (rule_id, dedup_key)
)
