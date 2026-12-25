//! Log records.

use crate::db::telemetry;

/// The test for `search` in `column`, and what it binds. There is an index of the words in a body.
pub fn contains(column: &str, search: String) -> (String, String) {
    let is_word = search.bytes().all(|byte| byte.is_ascii_alphanumeric());
    if column == "body" && is_word {
        (" AND hasToken(body, ?)".into(), search)
    } else {
        let test = format!(" AND {column} ILIKE ?");
        (test, telemetry::like_pattern(&search))
    }
}
