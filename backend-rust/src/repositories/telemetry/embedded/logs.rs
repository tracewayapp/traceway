//! Log records.

use crate::models::page::Page;

/// The test for `search` in `column`, and what it binds.
pub fn contains(column: &str, search: String) -> (String, String) {
    let test = format!(" AND instr(lower({column}),lower(?))>0");
    (test, search)
}

/// The statement for one `page` of the records that pass `test`, with what it binds.
pub fn ordered(
    test: &str,
    mut args: Vec<String>,
    order: &str,
    page: Page,
) -> (String, Vec<String>) {
    args.extend([page.size().to_string(), page.offset().to_string()]);
    let sql = format!("SELECT * FROM log_records WHERE {test} ORDER BY {order} LIMIT ? OFFSET ?");
    (sql, args)
}
