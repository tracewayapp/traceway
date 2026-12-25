//! What a request or a task run is read with.

/// The attributes of a run `e` as a map.
pub const ATTRIBUTES: &str = "e.attributes";
/// The time spent in the requests of a group.
pub const TIME_SPENT: &str = "count(*)*avg(e.duration)";
