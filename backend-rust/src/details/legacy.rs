//! What the modules without typed requests share. New code uses `http::page` and `details::find`.

use chrono::{DateTime, Utc};
use serde::Deserialize;
use serde_json::{Value, json};

use super::{Filter, graph::Graphs, near, recorded_at};
use crate::{
    date,
    error::{Result, internal, invalid},
    go_list,
    gobind::{self, Go},
    groups::{Page, Scope},
    http::Call,
    telemetry::{self, params_from_iter},
};

pub const FILTERS: Go = Go::Rows(
    "SessionAttributeFilter",
    &[
        ("key", Go::Text),
        ("value", Go::Text),
        ("exclude", Go::Flag),
        ("contains", Go::Flag),
    ],
);
pub const INSTANCES: gobind::Fields = &[
    ("fromDate", Go::Time),
    ("toDate", Go::Time),
    ("orderBy", Go::Text),
    ("sortDirection", Go::Text),
    ("pagination", gobind::PAGE),
];

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Search {
    pub from_date: Option<DateTime<Utc>>,
    pub to_date: Option<DateTime<Utc>>,
    pub pagination: Page,
    pub search: String,
    pub order_by: String,
    pub sort_direction: String,
    pub attribute_filters: Vec<Filter>,
}

impl Search {
    pub fn times(&self) -> Result<(DateTime<Utc>, DateTime<Utc>)> {
        self.from_date.zip(self.to_date).ok_or_else(invalid)
    }

    /// The page of `scope` this asks for and the total.
    pub fn page(
        &self,
        db: &telemetry::Connection,
        scope: &Scope,
        orders: &[&str],
        read: impl Fn(&telemetry::Row) -> telemetry::Result<Value>,
    ) -> Result {
        let offset = self.pagination.offset()?;
        let total = scope.count(db, "count(*)")?;
        let order = orders
            .iter()
            .find(|order| **order == self.order_by)
            .unwrap_or(&"recorded_at");
        let direction = if self.sort_direction == "asc" {
            "ASC"
        } else {
            "DESC"
        };
        let rows = db
            .prepare(&format!(
                "SELECT e.* {} ORDER BY e.{order} {direction} LIMIT {} OFFSET {offset}",
                scope.from, self.pagination.page_size
            ))?
            .query_map(params_from_iter(scope.args.iter()), |row| read(row))?
            .collect::<telemetry::Result<Vec<_>>>()?;
        Ok(json!({"data": go_list(rows), "pagination": self.pagination.response(total)}))
    }

    pub fn paginate(&self, mut data: Vec<Value>, order: &str) -> Result {
        let offset = self.pagination.offset()?;
        data.sort_by(|a, b| {
            let ordering = if a[order].is_number() {
                a[order].as_i64().cmp(&b[order].as_i64())
            } else {
                let time = |row: &Value| row[order].as_str().and_then(|at| date(at).ok());
                time(a).cmp(&time(b))
            };
            if self.sort_direction == "asc" {
                ordering
            } else {
                ordering.reverse()
            }
        });
        let pagination = self.pagination.response(data.len());
        let rows = data.into_iter().skip(offset);
        let rows = rows.take(self.pagination.page_size).collect();
        Ok(json!({"data": go_list(rows), "pagination": pagination}))
    }
}

/// `find`'s time bounds as SQL text. Only formatted UTC timestamps enter it, never what the client
/// sent.
pub fn bounds(call: &Call) -> Result<String> {
    let Some([from, to]) = recorded_at(&call.body).and_then(near) else {
        return Ok(String::new());
    };
    Ok(if cfg!(feature = "pgch") {
        format!(
            " AND recorded_at BETWEEN parseDateTime64BestEffort('{from}',9) AND parseDateTime64BestEffort('{to}',9)"
        )
    } else {
        format!(" AND recorded_at BETWEEN '{from}' AND '{to}'")
    })
}

/// The spans under the span that `row` was stored for.
pub fn detail(db: &telemetry::Connection, row: Value, _task: bool, _traced: bool) -> Result {
    let text = |key: &str| row[key].as_str().unwrap_or_default();
    let at = date(text("recordedAt"))?;
    let graph = Graphs::new(db).read(text("projectId"), text("traceId"), text("spanId"), at)?;
    let has_spans = !graph.spans.is_empty();
    let mut graph = serde_json::to_value(graph).map_err(internal)?;
    graph["hasSpans"] = json!(has_spans);
    Ok(graph)
}
