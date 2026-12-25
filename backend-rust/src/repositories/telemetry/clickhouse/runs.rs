//! What a request or a task run is read with.

/// The attributes of a run `e` as a map.
pub const ATTRIBUTES: &str = "JSONExtract(e.attributes,'Map(String, String)')";
/// The time spent in the requests of a group.
pub const TIME_SPENT: &str = "count(*)*quantile(0.5)(e.duration)";
