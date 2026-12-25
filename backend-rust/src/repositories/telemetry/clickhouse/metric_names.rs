/// Reads the names of the metrics in a table, each with the keys of its tags.
pub fn tag_keys(table: &str, tags: &str, within: &str) -> String {
    format!("SELECT name,groupUniqArrayArray(mapKeys({tags})) FROM {table} {within} GROUP BY name")
}

/// The table that knows every metric with points from a time on, and the start of the first of its
/// days, in milliseconds.
pub fn point_names(from: i64) -> (&'static str, i64) {
    const DAY: i64 = 86_400_000;
    ("metric_points_1d", from - DAY)
}
