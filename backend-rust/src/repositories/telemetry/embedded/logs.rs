//! Log records.

/// The test for `search` in `column`, and what it binds.
pub fn contains(column: &str, search: String) -> (String, String) {
    let test = format!(" AND instr(lower({column}),lower(?))>0");
    (test, search)
}
