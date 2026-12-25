//! Notification channels: the services a project's rules can send to.

use std::sync::Arc;

use axum::{
    Json, Router,
    extract::{Path, State},
    http::StatusCode,
    routing::{get, post, put},
};
use serde::Deserialize;
use serde_json::{Value, json};

use crate::{
    Connection,
    app::App,
    error::{Result, err, validation},
    json::object,
    middleware::{
        auth::Identity,
        endpoint::{Role, allow},
        extract::Body,
    },
    models::{name::Name, notification_channel::NotificationChannel, project::Project},
    notifications::{adapters::Adapter, delivery},
    oncall::{self, EscalationChannel},
    repositories::transactional::{
        escalation_policies,
        notification_channels::{self, ChannelEdit},
        organizations,
    },
    time::now,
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

/// The channel, or a 404.
fn find(db: &Connection, project: &Project, id: i64) -> Result<NotificationChannel> {
    notification_channels::find(db, &project.id, id)?.ok_or_else(|| err(404, "channel not found"))
}

fn list(State(app): State<Arc<App>>, project: Project) -> Result<Json<Value>> {
    let channels = notification_channels::list(&*app.read()?, &project.id)?;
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
    fn channel(&self, enabled: bool) -> ChannelEdit<'_> {
        ChannelEdit {
            name: self.name.as_str(),
            channel_type: &self.channel_type,
            config: &self.config,
            enabled,
        }
    }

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
) -> Result<(StatusCode, Json<NotificationChannel>)> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    organizations::lock(&tx, project.org)?;
    input.check(&tx, &project.id)?;
    let edit = input.channel(input.enabled.unwrap_or(true));
    let id = notification_channels::insert(&tx, &project.id, &edit, user.id, &now())?;
    let channel = find(&tx, &project, id)?;
    tx.commit()?;
    Ok((StatusCode::CREATED, Json(channel)))
}

fn update(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<i64>,
    Body(input): Body<Edit>,
) -> Result<Json<NotificationChannel>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    organizations::lock(&tx, project.org)?;
    input.check(&tx, &project.id)?;
    let old = find(&tx, &project, id)?;
    let edit = input.channel(input.enabled.unwrap_or(old.enabled));
    notification_channels::update(&tx, id, &edit, &now())?;
    let channel = find(&tx, &project, id)?;
    tx.commit()?;
    Ok(Json(channel))
}

fn delete(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<i64>,
) -> Result<Json<Value>> {
    notification_channels::delete(&*app.db()?, &project.id, id)?;
    Ok(Json(json!({"deleted": true})))
}

fn test(State(app): State<Arc<App>>, project: Project, Path(id): Path<i64>) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let channel = find(&tx, &project, id)?;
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
