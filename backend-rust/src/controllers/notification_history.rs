//! The notifications a project sent.

use std::sync::Arc;

use axum::{Json, Router, extract::State, routing::post};
use chrono::{DateTime, Utc};
use serde::{Deserialize, Serialize};

use crate::{
    app::App,
    db::telemetry,
    error::{Result, internal},
    middleware::{
        endpoint::{Role, allow},
        extract::Body,
    },
    models::{
        page::{Page, Paginated},
        project::Project,
    },
    time::{display_date, stamp},
};

pub fn routes() -> Router<Arc<App>> {
    Router::new().route(
        "/api/notification-history",
        post(allow(Role::Project, list).agents_read()),
    )
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct List {
    from_date: Option<DateTime<Utc>>,
    to_date: Option<DateTime<Utc>>,
    #[serde(default)]
    search: String,
    pagination: Page,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Fired {
    rule_id: i64,
    rule_type: String,
    rule_name: String,
    channel_type: String,
    channel_name: String,
    severity: String,
    subject: String,
    body: String,
    status: String,
    error_message: String,
    url: String,
    created_at: String,
}

/// The patterns that find a text whatever its case. SQLite only knows the case of ASCII letters, so
/// other text is also looked for as it was typed.
fn patterns(search: &str) -> Vec<String> {
    let typed = telemetry::like_pattern(search);
    if cfg!(any(feature = "pgch", feature = "duckdb")) {
        return vec![typed];
    }
    let lower = telemetry::like_pattern(&search.to_lowercase());
    if search.is_ascii() || lower == typed {
        vec![lower]
    } else {
        vec![lower, typed]
    }
}

/// Matches a column with the parameter at `place`.
fn matches(column: &str, place: usize) -> String {
    if cfg!(feature = "pgch") {
        format!("{column} ILIKE ?{place}")
    } else if cfg!(feature = "duckdb") {
        format!("lower({column}) LIKE lower(?{place}) ESCAPE '\\'")
    } else {
        format!("lower({column}) LIKE ?{place} ESCAPE '\\'")
    }
}

fn list(
    State(app): State<Arc<App>>,
    project: Project,
    Body(input): Body<List>,
) -> Result<Json<Paginated<Fired>>> {
    let page = input.pagination.check()?;
    let mut rows = "FROM fired_notifications WHERE project_id=?1".to_owned();
    let mut values = vec![project.id];
    if let Some(from) = input.from_date {
        values.push(stamp(from));
        rows += &format!(" AND fired_at>=?{}", values.len());
    }
    if let Some(to) = input.to_date {
        values.push(stamp(to));
        rows += &format!(" AND fired_at<=?{}", values.len());
    }
    if !input.search.is_empty() {
        let mut conditions = vec![];
        for pattern in patterns(&input.search) {
            values.push(pattern);
            let columns = ["rule_name", "channel_name", "subject"];
            conditions.extend(columns.map(|column| matches(column, values.len())));
        }
        rows += &format!(" AND ({})", conditions.join(" OR "));
    }
    let store = app.view(None)?;
    let total: i64 = store.query_row(
        &format!("SELECT count(*) {rows}"),
        telemetry::params_from_iter(values.iter()),
        |row| row.get(0),
    )?;
    let data = store
        .prepare(&format!(
            "SELECT * {rows} ORDER BY fired_at DESC LIMIT {} OFFSET {}",
            page.size(),
            page.offset()
        ))?
        .query_map(telemetry::params_from_iter(values.iter()), |row| {
            Ok(Fired {
                rule_id: row.get("rule_id")?,
                rule_type: row.get("rule_type")?,
                rule_name: row.get("rule_name")?,
                channel_type: row.get("channel_type")?,
                channel_name: row.get("channel_name")?,
                severity: row.get("severity")?,
                subject: row.get("subject")?,
                body: row.get("body")?,
                status: row.get("status")?,
                error_message: row.get("error_message")?,
                url: row.get("url")?,
                created_at: display_date(row.get("fired_at")?),
            })
        })?
        .collect::<telemetry::Result<_>>()?;
    Ok(Json(Paginated {
        data,
        pagination: page.of(usize::try_from(total).map_err(internal)?),
    }))
}

#[cfg(all(test, not(any(feature = "pgch", feature = "duckdb"))))]
mod tests {
    use super::*;

    #[test]
    fn sqlite_also_looks_for_what_was_typed() {
        assert_eq!(patterns("Api_1"), ["%api\\_1%"]);
        assert_eq!(patterns("Über"), ["%über%", "%Über%"]);
        assert_eq!(patterns("über"), ["%über%"]);
    }
}
