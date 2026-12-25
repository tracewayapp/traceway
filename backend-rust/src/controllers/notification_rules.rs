//! The rules as the notifications page edits them.

use std::sync::Arc;

use axum::{
    Json, Router,
    extract::{Path, State},
    http::StatusCode,
    routing::{get, post, put},
};
use chrono::{TimeDelta, Utc};
use serde::{Deserialize, de::DeserializeOwned};
use serde_json::{Value, json};

use crate::{
    Connection,
    app::App,
    error::{Result, err, invalid, validation},
    json::same,
    middleware::{
        auth::Identity,
        endpoint::{Role, allow},
        extract::{self, Body, Raw},
    },
    models::{
        name::Name,
        notification_rule::{Kind, NotificationRule},
        project::Project,
    },
    notifications::rules::{edit, metric, read_settings, release, slo},
    repositories::transactional::{
        notification_channels,
        notification_rules::{self, RuleEdit},
    },
    time::{now, stamp},
};

const DEFAULT_COOLDOWN: i64 = 15;

pub fn routes() -> Router<Arc<App>> {
    use Role::{Project, ProjectWriter};
    Router::new()
        .route(
            "/api/notification-rules",
            get(allow(Project, list).agents_read())
                .post(allow(ProjectWriter, create).agents_write()),
        )
        .route(
            "/api/notification-rules/{id}",
            put(allow(ProjectWriter, update).agents_write())
                .delete(allow(ProjectWriter, delete).agents_write()),
        )
        .route(
            "/api/notification-rules/{id}/toggle",
            post(allow(ProjectWriter, toggle).agents_write()),
        )
        .route(
            "/api/notification-rules/{id}/snooze",
            post(allow(ProjectWriter, snooze).agents_write()),
        )
}

/// The rule, or a 404. Until the transaction ends nobody else can change it.
fn lock(tx: &Connection, project: &Project, id: i64) -> Result<NotificationRule> {
    notification_rules::lock(tx, &project.id, id)?.ok_or_else(|| err(404, "rule not found"))
}

fn list(State(app): State<Arc<App>>, project: Project) -> Result<Json<Value>> {
    let rules = notification_rules::list(&*app.read()?, &project.id)?;
    Ok(Json(json!({"rules": rules})))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Edit {
    #[serde(default)]
    name: Name,
    #[serde(default)]
    channel_id: i64,
    #[serde(default)]
    rule_type: String,
    #[serde(default)]
    config: Value,
    #[serde(default)]
    severity: String,
    #[serde(default)]
    cooldown_minutes: i64,
}

impl Edit {
    fn check(&self) -> Result<Kind> {
        self.name.check()?;
        let kind = Kind::parse(&self.rule_type).ok_or_else(|| validation("Invalid rule type."))?;
        if !matches!(self.severity.as_str(), "" | "info" | "warning" | "critical") {
            return Err(validation(
                "Severity must be critical, warning, info, or empty for auto.",
            ));
        }
        Ok(kind)
    }

    /// What can only be told from the project the rule is in.
    fn check_references(&self, tx: &Connection, project: &str, kind: Kind) -> Result<()> {
        if !notification_channels::exists(tx, project, self.channel_id)? {
            return Err(validation("Channel not found in this project."));
        }
        let config = &self.config;
        match kind {
            Kind::MetricThreshold => required::<metric::Settings>(config)?.validate(),
            Kind::MetricReleaseRegression => required::<release::Settings>(config)?.validate(),
            Kind::SloBurnRate => required::<slo::BurnRate>(config)?.validate(tx, project),
            Kind::SloBudgetConsumed => required::<slo::Budget>(config)?.validate(tx, project),
            _ => Ok(()),
        }
    }

    fn rule(&self) -> RuleEdit<'_> {
        RuleEdit {
            name: self.name.as_str(),
            channel: self.channel_id,
            rule_type: &self.rule_type,
            config: &self.config,
            severity: &self.severity,
            cooldown_minutes: self.cooldown(),
        }
    }

    fn cooldown(&self) -> i64 {
        if self.cooldown_minutes > 0 {
            self.cooldown_minutes
        } else {
            DEFAULT_COOLDOWN
        }
    }
}

fn required<T: DeserializeOwned + Default>(config: &Value) -> Result<T> {
    if config.is_null() {
        return Err(validation("The rule configuration is required."));
    }
    read_settings(config)
}

fn create(
    State(app): State<Arc<App>>,
    project: Project,
    user: Identity,
    Body(input): Body<Edit>,
) -> Result<(StatusCode, Json<NotificationRule>)> {
    let kind = input.check()?;
    let mut db = app.db()?;
    let tx = db.transaction()?;
    input.check_references(&tx, &project.id, kind)?;
    let id = notification_rules::insert(&tx, &project.id, &input.rule(), user.id, &now())?;
    let rule = lock(&tx, &project, id)?;
    tx.commit()?;
    Ok((StatusCode::CREATED, Json(rule)))
}

fn update(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<i64>,
    Body(input): Body<Edit>,
) -> Result<Json<NotificationRule>> {
    let kind = input.check()?;
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let old = lock(&tx, &project, id)?;
    input.check_references(&tx, &project.id, kind)?;
    let other = old.rule_type != input.rule_type
        || old.channel_id != input.channel_id
        || !same(&old.config, &input.config);
    if other {
        edit::reset(&tx, &old)?;
    }
    notification_rules::update(&tx, id, &input.rule(), &now())?;
    let rule = lock(&tx, &project, id)?;
    tx.commit()?;
    if other {
        app.rules.forget(rule.id);
    }
    Ok(Json(rule))
}

fn delete(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<i64>,
) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    if let Some(rule) = notification_rules::lock(&tx, &project.id, id)? {
        edit::remove(&tx, &rule)?;
        tx.commit()?;
        app.rules.forget(rule.id);
    }
    Ok(Json(json!({"deleted": true})))
}

#[derive(Default, Deserialize)]
struct Toggle {
    /// The other state when it is left out.
    enabled: Option<bool>,
}

/// The body is optional.
fn toggle(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<i64>,
    Raw(body): Raw,
) -> Result<Json<NotificationRule>> {
    let input: Toggle = if body.trim_ascii().is_empty() {
        Toggle::default()
    } else {
        extract::json(&body)?
    };
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let old = lock(&tx, &project, id)?;
    let enabled = input.enabled.unwrap_or(!old.enabled);
    if !enabled {
        edit::reset(&tx, &old)?;
    }
    notification_rules::set_enabled(&tx, id, enabled, &now())?;
    let rule = lock(&tx, &project, id)?;
    tx.commit()?;
    if !enabled {
        app.rules.forget(rule.id);
    }
    Ok(Json(rule))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Snooze {
    /// Wakes the rule up when it is not positive.
    #[serde(default)]
    duration_minutes: i64,
}

fn snooze(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<i64>,
    Body(input): Body<Snooze>,
) -> Result<Json<NotificationRule>> {
    let until = match input.duration_minutes {
        ..1 => None,
        minutes => {
            let end = TimeDelta::try_minutes(minutes)
                .and_then(|span| Utc::now().checked_add_signed(span))
                .ok_or_else(invalid)?;
            Some(stamp(end))
        }
    };
    let mut db = app.db()?;
    let tx = db.transaction()?;
    lock(&tx, &project, id)?;
    notification_rules::snooze(&tx, id, until.as_deref(), &now())?;
    let rule = lock(&tx, &project, id)?;
    tx.commit()?;
    Ok(Json(rule))
}
