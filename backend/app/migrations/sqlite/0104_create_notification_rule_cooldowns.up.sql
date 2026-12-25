CREATE TABLE IF NOT EXISTS notification_rule_cooldowns (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    rule_id INTEGER NOT NULL REFERENCES notification_rules(id) ON DELETE CASCADE,
    token_key VARCHAR(64) NOT NULL DEFAULT '',
    last_fired_at DATETIME NOT NULL,
    UNIQUE (rule_id, token_key)
);
