//! Sessions behind the worst values of a metric.

use std::{collections::HashMap, sync::Arc};

use axum::{Json, extract::State};
use chrono::{DateTime, Utc};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

use super::{check_filters, validate};
use crate::{
    app::App,
    controllers::account::Project,
    db::telemetry,
    error::{Result, invalid},
    json::or_default,
    middleware::extract::Body,
    time::stamp,
};

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Search {
    name: String,
    from: DateTime<Utc>,
    to: DateTime<Utc>,
    #[serde(default, deserialize_with = "or_default")]
    tag_filters: HashMap<String, String>,
}

#[derive(Serialize)]
pub(super) struct Exemplars {
    exemplars: Vec<Exemplar>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Exemplar {
    name: String,
    recorded_at: DateTime<Utc>,
    dims: Value,
    value: f64,
    session_id: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    target: String,
}

pub(super) fn list(
    State(app): State<Arc<App>>,
    project: Project,
    Body(search): Body<Search>,
) -> Result<Json<Exemplars>> {
    if search.name.is_empty() {
        return Err(invalid());
    }
    validate(search.from, search.to)?;
    check_filters(search.tag_filters.len())?;
    let mut sql = "SELECT recorded_at,dims,value,session_id,target FROM metric_exemplars
        WHERE project_id=? AND name=? AND recorded_at BETWEEN ? AND ?"
        .to_owned();
    let mut args = vec![
        project.id,
        search.name.clone(),
        stamp(search.from),
        stamp(search.to),
    ];
    for (key, value) in search.tag_filters {
        sql += &format!(" AND {}=?", telemetry::json_value("dims"));
        args.extend([format!("$.{}", json!(key)), value]);
    }
    sql += " ORDER BY value DESC LIMIT 20";
    let exemplars = telemetry::collect(&*app.view(None)?, &sql, args, |row| {
        Ok(Exemplar {
            name: search.name.clone(),
            recorded_at: telemetry::time(row.get(0)?)?,
            dims: row.get(1)?,
            value: row.get(2)?,
            session_id: row.get(3)?,
            target: row.get(4)?,
        })
    })?;
    Ok(Json(Exemplars { exemplars }))
}
