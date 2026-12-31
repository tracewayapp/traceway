//! Log records.

use crate::{db::telemetry, models::page::Page};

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

/// The statement for one `page` of the records that pass `test`, with what it binds. ClickHouse would
/// read the texts of all of them to sort them, so it looks for the page first.
pub fn ordered(test: &str, args: Vec<String>, order: &str, page: Page) -> (String, Vec<String>) {
    let size = page.size().to_string();
    let sql = format!(
        "SELECT * FROM log_records PREWHERE (timestamp,id) IN (
            SELECT timestamp,id FROM log_records WHERE {test} ORDER BY {order} LIMIT ? OFFSET ?
        ) WHERE {test} ORDER BY {order} LIMIT ?"
    );
    let on_page = [args.clone(), vec![size.clone(), page.offset().to_string()]];
    (sql, [on_page.concat(), args, vec![size]].concat())
}
