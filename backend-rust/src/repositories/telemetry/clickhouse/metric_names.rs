/// Reads the names of the metrics in a table, each with the keys of its tags.
pub fn tag_keys(table: &str, tags: &str, within: &str) -> String {
    format!("SELECT name,groupUniqArrayArray(mapKeys({tags})) FROM {table} {within} GROUP BY name")
}
