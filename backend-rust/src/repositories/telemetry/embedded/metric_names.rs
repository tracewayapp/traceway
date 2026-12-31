/// Reads the names of the metrics in a table, each with the tags of one of its series.
pub fn tag_keys(table: &str, tags: &str, within: &str) -> String {
    format!("SELECT DISTINCT name,{tags} FROM {table} {within}")
}

/// The table that knows every metric with points from a time on.
pub fn point_names(from: i64) -> (&'static str, i64) {
    ("metric_points", from)
}
