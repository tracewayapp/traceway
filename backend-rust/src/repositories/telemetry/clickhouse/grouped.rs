//! Lists of groups, which ClickHouse orders and cuts.

use crate::{
    db::telemetry, error::Result, models::ai_trace::Search,
    repositories::telemetry::grouped::Grouped,
};

/// The page `search` asks for, and how many groups there are. `count` reads how many.
pub fn list<T>(
    db: &telemetry::Connection,
    groups: &Grouped<T>,
    search: &Search,
    count: impl FnOnce() -> Result<usize>,
    _: impl FnOnce(&mut Vec<T>) -> Result<()>,
) -> Result<(Vec<T>, usize)> {
    Ok((page(groups, db, search)?, count()?))
}

/// The page `search` asks for, ordered and cut by the store.
pub fn page<T>(groups: &Grouped<T>, db: &telemetry::Connection, search: &Search) -> Result<Vec<T>> {
    let sql = format!(
        "{} ORDER BY {} {},{} LIMIT {} OFFSET {}",
        groups.select(),
        groups.order(search).0,
        if search.ascending() { "ASC" } else { "DESC" },
        groups.columns[0].0,
        search.pagination.size(),
        search.pagination.offset(),
    );
    telemetry::collect(db, &sql, &groups.args, groups.read)
}

/// The distinct values of `column` in a group, separated by commas.
pub fn distinct(column: &str) -> String {
    format!("arrayStringConcat(groupUniqArray({column}),',')")
}
