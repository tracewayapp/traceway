//! Captures: for a while, one device, user or session uploads everything it records.

use std::sync::Arc;

use axum::{
    Json,
    extract::{Path, State},
    http::StatusCode,
};
use chrono::{Duration, Utc};
use serde::Deserialize;
use serde_json::{Value, json};
use uuid::Uuid;

use crate::{
    app::App,
    db::peers::changed,
    error::{Result, internal, validation},
    json::canonical,
    middleware::{auth::Identity, extract::Body},
    models::{
        project::Project,
        sdk_config::{Capture, NewCapture},
    },
    repositories::transactional::{projects, sdk_config},
    sdk::{check, conditions::Conditions, heartbeat, settings::CaptureActions},
    time::stamp,
};

const MAX_ACTIVE: usize = 20;

pub fn list(State(app): State<Arc<App>>, project: Project) -> Result<Json<Value>> {
    let db = app.read()?;
    check(&db, &project.id)?;
    Ok(Json(json!({
        "data": sdk_config::captures(&db, &project.id)?,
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
    projects::lock(&tx, &project.id)?;
    let captures = sdk_config::captures(&tx, &project.id)?;
    if captures.iter().filter(|capture| capture.active).count() >= MAX_ACTIVE {
        return Err(validation("a project can have at most 20 active captures"));
    }
    sdk_config::insert_capture(
        &tx,
        &NewCapture {
            id: &id,
            project: &project.id,
            label: &label,
            conditions: &conditions,
            actions: &actions,
            expires_at: &expires,
            created_by: user.id,
        },
    )?;
    let capture = sdk_config::captures(&tx, &project.id)?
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
    sdk_config::cancel_capture(&tx, &project.id, &id.to_string())?;
    changed(&tx, "sdk_config_changed", &project.id)?;
    tx.commit()?;
    Ok(Json(json!({})))
}
