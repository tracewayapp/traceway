//! Profiles in ClickHouse.

/// Joins each sample with its stack. A stack is stored again until its parts merge, and ANY INNER
/// would keep one sample of each stack too.
pub const JOIN: &str = "LEFT SEMI JOIN";
