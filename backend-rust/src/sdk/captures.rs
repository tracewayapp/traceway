//! Captures: for a while, one device, user or session uploads everything it records.

use std::sync::Arc;

use axum::{
    Json,
    extract::{Path, State},
    http::StatusCode,
};
use chrono::{Duration, Utc};
use rusqlite::params;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use uuid::Uuid;

use super::{check, conditions::Conditions, heartbeat, lock, settings::CaptureActions};
use crate::{
    Connection, Row,
    app::App,
    controllers::account::Project,
    db::peers::changed,
    error::{Result, internal, validation},
    json::canonical,
    middleware::{auth::Identity, extract::Body},
    time::{date, display_date, now, stamp},
};

const MAX_ACTIVE: usize = 20;

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Capture {
    delivered_at: Option<String>,
    applied_at: Option<String>,
    received_at: Option<String>,
    pub id: String,
    project_id: String,
    label: String,
    pub conditions: Value,
    pub actions: Value,
    pub expires_at: String,
    cancelled_at: Option<String>,
    created_by: Option<i64>,
    created_at: String,
    pub active: bool,
    status: &'static str,
}

impl Capture {
    fn read(row: &Row) -> rusqlite::Result<Self> {
        let time = |column| {
            let time: rusqlite::Result<Option<String>> = row.get(column);
            time.map(|time| time.map(display_date))
        };
        let expires_at = display_date(row.get("expires_at")?);
        let cancelled_at = time("cancelled_at")?;
        let mut capture = Self {
            delivered_at: time("delivered_at")?,
            applied_at: time("applied_at")?,
            received_at: time("received_at")?,
            id: row.get("id")?,
            project_id: row.get("project_id")?,
            label: row.get("label")?,
            conditions: row.get("conditions")?,
            actions: row.get("actions")?,
            active: cancelled_at.is_none() && date(&expires_at).is_ok_and(|end| end > Utc::now()),
            expires_at,
            cancelled_at,
            created_by: row.get("created_by")?,
            created_at: display_date(row.get("created_at")?),
            status: "",
        };
        capture.status = capture.status();
        Ok(capture)
    }

    /// How far the capture got, as the dashboard shows it.
    fn status(&self) -> &'static str {
        if self.cancelled_at.is_some() {
            return "Cancelled";
        }
        let received = self.received_at.is_some();
        match self.active {
            true if received => "Collecting",
            true if self.applied_at.is_some() => "Applied · awaiting data",
            true if self.delivered_at.is_some() => "Delivered · awaiting acknowledgement",
            true => "Waiting for client",
            false if received => "Completed",
            false => "Expired · no data received",
        }
    }

    /// The active captures of a project, then the latest others.
    pub fn of(db: &Connection, project: &str) -> Result<Vec<Self>> {
        let captures = db
            .prepare(
                "SELECT id,project_id,label,
                    conditions,actions,expires_at,cancelled_at,created_by,created_at,delivered_at,
                    applied_at,received_at
                FROM sdk_captures WHERE project_id=?
                ORDER BY CASE WHEN cancelled_at IS NULL AND expires_at>? THEN 0 ELSE 1 END,
                    created_at DESC
                LIMIT 50",
            )?
            .query_map(params![project, now()], Self::read)?
            .collect::<rusqlite::Result<_>>()?;
        Ok(captures)
    }
}

pub fn list(State(app): State<Arc<App>>, project: Project) -> Result<Json<Value>> {
    let db = app.read()?;
    check(&db, &project.id)?;
    Ok(Json(json!({
        "data": Capture::of(&db, &project.id)?,
        "heartbeatIntervalSeconds": heartbeat(),
    })))
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Create {
    target: Target,
    duration_minutes: i64,
    lookback_seconds: Option<f64>,
    replay: Option<bool>,
    label: String,
}

#[derive(Default, Deserialize)]
#[serde(default)]
struct Target {
    kind: String,
    key: String,
    value: String,
}

impl Target {
    /// The attribute that says who is captured, and its value.
    fn attribute(&self) -> Option<(&str, &str)> {
        let key = match self.kind.as_str() {
            "instance" => "service.instance.id",
            "user" => "user.id",
            "session" => "session.id",
            "attribute" => &self.key,
            _ => return None,
        };
        let value = self.value.trim();
        let fits = (1..=128).contains(&key.len()) && (1..=256).contains(&value.len());
        fits.then_some((key, value))
    }
}

pub fn create(
    State(app): State<Arc<App>>,
    project: Project,
    user: Identity,
    Body(input): Body<Create>,
) -> Result<(StatusCode, Json<Capture>)> {
    let (key, value) = input.target.attribute().ok_or_else(|| {
        validation(
            "target needs a kind (instance, user, session or attribute with a key) and a value",
        )
    })?;
    if !(1..=1440).contains(&input.duration_minutes) {
        return Err(validation("durationMinutes must be between 1 and 1440"));
    }
    let lookback = input.lookback_seconds.unwrap_or(600.);
    if !(0.0..=86400.).contains(&lookback) {
        return Err(validation("lookbackSeconds must be between 0 and 86400"));
    }
    let conditions = canonical(&Conditions::only(key, value)).map_err(internal)?;
    let actions = canonical(&CaptureActions {
        lookback_seconds: Some(lookback),
        signals: Some(vec!["*".into()]),
        replay: Some(input.replay.unwrap_or(true)),
    })
    .map_err(internal)?;
    let label = match input.label.trim() {
        "" => format!("{key} = {value}"),
        label => label.to_owned(),
    };
    let id = Uuid::now_v7().to_string();
    let expires = stamp(Utc::now() + Duration::minutes(input.duration_minutes));

    let mut db = app.db()?;
    let tx = db.transaction()?;
    check(&tx, &project.id)?;
    lock(&tx, &project)?;
    let captures = Capture::of(&tx, &project.id)?;
    if captures.iter().filter(|capture| capture.active).count() >= MAX_ACTIVE {
        return Err(validation("a project can have at most 20 active captures"));
    }
    tx.execute(
        "INSERT INTO sdk_captures(id,project_id,label,conditions,actions,expires_at,created_by,
            created_at)
        VALUES(?,?,?,?,?,?,?,?)",
        params![
            id,
            project.id,
            label,
            conditions,
            actions,
            expires,
            user.id,
            now()
        ],
    )?;
    let capture = Capture::of(&tx, &project.id)?
        .into_iter()
        .find(|capture| capture.id == id)
        .ok_or_else(|| internal("the new capture is not among the active ones"))?;
    changed(&tx, "sdk_config_changed", &project.id)?;
    tx.commit()?;
    Ok((StatusCode::CREATED, Json(capture)))
}

pub fn cancel(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<Uuid>,
) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    check(&tx, &project.id)?;
    tx.execute(
        "UPDATE sdk_captures SET cancelled_at=?
        WHERE project_id=? AND id=? AND cancelled_at IS NULL",
        params![now(), project.id, id.to_string()],
    )?;
    changed(&tx, "sdk_config_changed", &project.id)?;
    tx.commit()?;
    Ok(Json(json!({})))
}
