//! Lists of groups of calls, which the stores compute as far as they can.

use std::{cmp::Ordering, collections::HashMap};

use super::quantiles::{percentile, runs};
pub use super::store::grouped::{distinct, list};
use crate::{db::telemetry, error::Result, models::ai_trace::Search};

/// The columns such a list can be ordered by, and how two of its rows compare. The first is what it
/// is ordered by when a request names none of them.
pub type Orders<T> = &'static [(&'static str, fn(&T, &T) -> Ordering)];

pub struct Grouped<T: 'static> {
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

    pub fn order(&self, search: &Search) -> (&'static str, fn(&T, &T) -> Ordering) {
        let mut orders = self.orders.iter();
        *orders
            .find(|(name, _)| *name == search.order_by)
            .unwrap_or(&self.orders[0])
    }
}

/// The quantiles `qs` of the numbers `sql` selects as (0, group, number), by group. Only SQLite needs
/// them: it has no function for quantiles.
pub fn quantiles<const N: usize>(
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
pub fn number(row: &telemetry::Row, column: &str) -> Result<f64> {
    Ok(row.get::<_, Option<f64>>(column)?.unwrap_or_default())
}

/// A sum of integers as an integer: DuckDB answers one that is wider than its columns.
pub fn whole_sum(column: &str) -> String {
    format!("CAST(sum({column}) AS BIGINT)")
}
