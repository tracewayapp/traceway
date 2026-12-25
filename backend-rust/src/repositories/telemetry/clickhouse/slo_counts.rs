//! The sessions of ClickHouse, which keeps every write of one until it merges them.

pub const SESSIONS: &str = "sessions FINAL";
