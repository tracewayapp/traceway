use crate::db::telemetry::like_pattern;

/// The patterns that find a text whatever its case.
pub fn patterns(search: &str) -> Vec<String> {
    vec![like_pattern(search)]
}

/// Matches a column with the parameter at `place`.
pub fn matches(column: &str, place: usize) -> String {
    format!("lower({column}) LIKE lower(?{place}) ESCAPE '\\'")
}
