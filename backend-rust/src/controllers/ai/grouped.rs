//! Lists of groups of calls, which the stores compute as far as they can.

use std::{cmp::Ordering, collections::HashMap};

use super::Search;
use crate::{
    db::telemetry,
    error::Result,
    repositories::telemetry::quantiles::{percentile, runs},
};

/// The columns such a list can be ordered by, and how two of its rows compare. The first is what it
/// is ordered by when a request names none of them.
pub(super) type Orders<T> = &'static [(&'static str, fn(&T, &T) -> Ordering)];

pub(super) struct Grouped<T: 'static> {
    /// The name and the SQL of each column.
    pub columns: Vec<(&'static str, String)>,
    /// What follows the columns, up to the order.
    pub from: String,
    pub args: Vec<String>,
    pub orders: Orders<T>,
    pub read: fn(&telemetry::Row) -> Result<T>,
}

impl<T> Grouped<T> {
    pub fn select(&self) -> String {
        let columns: Vec<_> = self
            .columns
            .iter()
            .map(|(name, sql)| format!("{sql} AS {name}"))
            .collect();
        format!("SELECT {} {}", columns.join(","), self.from)
    }

    fn order(&self, search: &Search) -> (&'static str, fn(&T, &T) -> Ordering) {
        let mut orders = self.orders.iter();
        *orders
            .find(|(name, _)| *name == search.order_by)
            .unwrap_or(&self.orders[0])
    }

    /// The page `search` asks for, ordered and cut by the store.
    pub fn page(&self, db: &telemetry::Connection, search: &Search) -> Result<Vec<T>> {
        let sql = format!(
            "{} ORDER BY {} {} LIMIT {} OFFSET {}",
            self.select(),
            self.order(search).0,
            if search.ascending() { "ASC" } else { "DESC" },
            search.pagination.size(),
            search.pagination.offset(),
        );
        telemetry::collect(db, &sql, &self.args, self.read)
    }

    /// Every group, for what a store cannot order by itself.
    pub fn all(&self, db: &telemetry::Connection) -> Result<Vec<T>> {
        telemetry::collect(db, &self.select(), &self.args, self.read)
    }

    /// The page `search` asks for out of `all` the groups.
    pub fn cut(&self, mut all: Vec<T>, search: &Search) -> Vec<T> {
        let (_, compare) = self.order(search);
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
}

/// The quantiles `qs` of the numbers `sql` selects as (0, group, number), by group. Only SQLite needs
/// them: it has no function for quantiles.
pub(super) fn quantiles<const N: usize>(
    db: &telemetry::Connection,
    sql: &str,
    args: &[String],
    qs: [f64; N],
) -> Result<HashMap<String, [f64; N]>> {
    let mut found = HashMap::new();
    runs(db, sql, args, |_, group, sorted| {
        found.insert(group, qs.map(|q| percentile(sorted, q)));
    })?;
    Ok(found)
}

/// An aggregate, which is 0 when it is NULL.
pub(super) fn number(row: &telemetry::Row, column: &str) -> Result<f64> {
    Ok(row.get::<_, Option<f64>>(column)?.unwrap_or_default())
}

/// A sum of integers as an integer: DuckDB answers one that is wider than its columns.
pub(super) fn whole_sum(column: &str) -> String {
    format!("CAST(sum({column}) AS BIGINT)")
}

/// The distinct values of `column` in a group, separated by commas.
pub(super) fn distinct(column: &str) -> String {
    if cfg!(feature = "pgch") {
        format!("arrayStringConcat(groupUniqArray({column}),',')")
    } else if cfg!(feature = "duckdb") {
        format!("string_agg(DISTINCT {column},',')")
    } else {
        format!("group_concat(DISTINCT {column})")
    }
}
