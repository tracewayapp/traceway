//! Reasons of session recordings in ClickHouse.

/// ClickHouse merges rows with the same key by itself.
pub const ON_CONFLICT: &str = "";
