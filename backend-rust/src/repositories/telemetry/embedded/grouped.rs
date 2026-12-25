//! Lists of groups, which are all read to order them.

use crate::{
    db::telemetry, error::Result, models::ai_trace::Search,
    repositories::telemetry::grouped::Grouped,
};

/// The page `search` asks for, and how many groups there are. `complete` adds what the store could
/// not compute.
pub fn list<T>(
    db: &telemetry::Connection,
    groups: &Grouped<T>,
    search: &Search,
    _: impl FnOnce() -> Result<usize>,
    complete: impl FnOnce(&mut Vec<T>) -> Result<()>,
) -> Result<(Vec<T>, usize)> {
    let mut found = all(groups, db)?;
    complete(&mut found)?;
    let count = found.len();
    Ok((cut(groups, found, search), count))
}

/// Every group in the order of its key, for what a store cannot order by itself.
pub fn all<T>(groups: &Grouped<T>, db: &telemetry::Connection) -> Result<Vec<T>> {
    let sql = format!("{} ORDER BY 1", groups.select());
    telemetry::collect(db, &sql, &groups.args, groups.read)
}

/// The page `search` asks for out of `all` the groups.
pub fn cut<T>(groups: &Grouped<T>, mut all: Vec<T>, search: &Search) -> Vec<T> {
    let (_, compare) = groups.order(search);
    all.sort_by(|a, b| {
        if search.ascending() {
            compare(a, b)
        } else {
            compare(b, a)
        }
    });
    let page = search.pagination;
    all.into_iter()
        .skip(page.offset())
        .take(page.size())
        .collect()
}
