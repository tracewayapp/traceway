//! Notification channels: the services a project's rules can send to.

use std::sync::Arc;

use axum::{
    Json, Router,
    extract::{Path, State},
    http::StatusCode,
    routing::{get, post, put},
};
use rusqlite::{OptionalExtension, params};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

use crate::{
    Connection, Row,
    app::App,
    error::{Result, err, validation},
    json::object,
    middleware::{
        auth::Identity,
        endpoint::{Role, allow},
        extract::Body,
    },
    models::project::Project,
    time::{display_date, now},
};
use crate::{
    db::dialect::config_column,
    models::name::Name,
    notifications::{adapters::Adapter, delivery},
    oncall::{self, EscalationChannel},
    repositories::transactional::escalation_policies,
};

const ESCALATION: &str = "escalation";

pub fn routes() -> Router<Arc<App>> {
    use Role::{Project, ProjectWriter};
    Router::new()
        .route(
            "/api/notification-channels",
            get(allow(Project, list).agents_read())
                .post(allow(ProjectWriter, create).agents_write()),
        )
        .route(
            "/api/notification-channels/{id}",
            put(allow(ProjectWriter, update).agents_write())
                .delete(allow(ProjectWriter, delete).agents_write()),
        )
        .route(
            "/api/notification-channels/{id}/test",
            post(allow(ProjectWriter, test).agents_write()),
        )
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Channel {
    id: i64,
    project_id: String,
    name: String,
    channel_type: String,
    config: Value,
    enabled: bool,
    created_by: Option<i64>,
    created_at: String,
    updated_at: String,
}

impl Channel {
    fn read(row: &Row) -> rusqlite::Result<Self> {
        Ok(Self {
            id: row.get("id")?,
            project_id: row.get("project_id")?,
            name: row.get("name")?,
            channel_type: row.get("channel_type")?,
            config: row.get("config")?,
            enabled: row.get("enabled")?,
            created_by: row.get("created_by")?,
            created_at: display_date(row.get("created_at")?),
            updated_at: display_date(row.get("updated_at")?),
        })
    }

    fn find(db: &Connection, project: &str, id: i64) -> Result<Self> {
        db.query_row(
            "SELECT * FROM notification_channels WHERE project_id=? AND id=?",
            params![project, id],
            Self::read,
        )
        .optional()?
        .ok_or_else(|| err(404, "channel not found"))
    }
}

pub fn exists(db: &Connection, project: &str, id: i64) -> Result<bool> {
    Ok(db
        .prepare("SELECT 1 FROM notification_channels WHERE project_id=? AND id=?")?
        .exists(params![project, id])?)
}

fn list(State(app): State<Arc<App>>, project: Project) -> Result<Json<Value>> {
    let channels = app
        .read()?
        .prepare(
            "SELECT * FROM notification_channels WHERE project_id=? ORDER BY created_at DESC,id DESC",
        )?
        .query_map([&project.id], Channel::read)?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    Ok(Json(json!({"channels": channels})))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Edit {
    #[serde(default)]
    name: Name,
    #[serde(default)]
    channel_type: String,
    #[serde(default)]
    config: Value,
    enabled: Option<bool>,
}

fn escalation(config: &Value) -> EscalationChannel {
    object(config).unwrap_or_default()
}

impl Edit {
    fn check(&self, tx: &Connection, project: &str) -> Result<()> {
        self.name.check()?;
        let (kind, config) = (self.channel_type.as_str(), &self.config);
        if kind == ESCALATION {
            let policy = escalation(config).policy_id;
            if policy == 0 {
                return Err(validation("An escalation policy is required."));
            }
            if !escalation_policies::belongs_to(tx, project, policy)? {
                return Err(validation(
                    "Escalation policy not found in this project's organization.",
                ));
            }
            return Ok(());
        }
        // Text messages go to people, who verify their number first.
        match Adapter::read(kind, config).filter(|_| kind != "sms") {
            Some(adapter) => adapter?.validate(),
            None => Err(validation(
                "Channel type must be one of: email, webhook, slack, github, pushover, telegram, escalation.",
            )),
        }
    }
}

fn create(
    State(app): State<Arc<App>>,
    project: Project,
    user: Identity,
    Body(input): Body<Edit>,
) -> Result<(StatusCode, Json<Channel>)> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    input.check(&tx, &project.id)?;
    let id = tx.query_row(
        "INSERT INTO notification_channels(project_id,name,channel_type,config,enabled,created_by,
            created_at,updated_at)
        VALUES(?,?,?,?,?,?,?,?7) RETURNING id",
        params![
            project.id,
            input.name.as_str(),
            input.channel_type,
            config_column(&input.config),
            input.enabled.unwrap_or(true),
            user.id,
            now()
        ],
        |row| row.get(0),
    )?;
    let channel = Channel::find(&tx, &project.id, id)?;
    tx.commit()?;
    Ok((StatusCode::CREATED, Json(channel)))
}

fn update(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<i64>,
    Body(input): Body<Edit>,
) -> Result<Json<Channel>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    input.check(&tx, &project.id)?;
    let old = Channel::find(&tx, &project.id, id)?;
    tx.execute(
        "UPDATE notification_channels SET name=?,channel_type=?,config=?,enabled=?,updated_at=? WHERE id=?",
        params![
            input.name.as_str(),
            input.channel_type,
            config_column(&input.config),
            input.enabled.unwrap_or(old.enabled),
            now(),
            id
        ],
    )?;
    let channel = Channel::find(&tx, &project.id, id)?;
    tx.commit()?;
    Ok(Json(channel))
}

fn delete(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<i64>,
) -> Result<Json<Value>> {
    app.db()?.execute(
        "DELETE FROM notification_channels WHERE project_id=? AND id=?",
        params![project.id, id],
    )?;
    Ok(Json(json!({"deleted": true})))
}

fn test(State(app): State<Arc<App>>, project: Project, Path(id): Path<i64>) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let channel = Channel::find(&tx, &project.id, id)?;
    if channel.channel_type != ESCALATION {
        drop(tx);
        drop(db);
        return delivery::test(&channel.channel_type, &channel.config);
    }
    let policy = escalation(&channel.config).policy_id;
    oncall::test_page(&tx, &project.id, (id, &channel.name), policy)?;
    tx.commit()?;
    oncall::wake();
    Ok(Json(json!({"success": true})))
}
