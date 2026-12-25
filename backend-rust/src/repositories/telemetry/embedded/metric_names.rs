/// Reads the names of the metrics in a table, each with the tags of one of its series.
pub fn tag_keys(table: &str, tags: &str, within: &str) -> String {
    format!("SELECT DISTINCT name,{tags} FROM {table} {within}")
}
