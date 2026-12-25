CREATE TABLE IF NOT EXISTS notification_rule_cooldowns (
    id SERIAL PRIMARY KEY,
    rule_id INT NOT NULL REFERENCES notification_rules(id) ON DELETE CASCADE,
    token_key VARCHAR(64) NOT NULL DEFAULT '',
    last_fired_at TIMESTAMPTZ NOT NULL,
    UNIQUE (rule_id, token_key)
)
