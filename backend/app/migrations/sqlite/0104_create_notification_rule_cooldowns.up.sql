CREATE TABLE IF NOT EXISTS notification_rule_cooldowns (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    rule_id INTEGER NOT NULL REFERENCES notification_rules(id) ON DELETE CASCADE,
    dedup_key VARCHAR(300) NOT NULL,
    last_fired_at DATETIME NOT NULL,
    UNIQUE (rule_id, dedup_key)
);
