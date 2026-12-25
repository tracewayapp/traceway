//! The rules as the notifications page edits them.

use std::sync::Arc;

use axum::{
    Json, Router,
    extract::{Path, State},
    http::StatusCode,
    routing::{get, post, put},
};
use chrono::{TimeDelta, Utc};
use rusqlite::{OptionalExtension, params};
use serde::{Deserialize, Serialize, de::DeserializeOwned};
use serde_json::{Value, json};

use crate::notifications::rules::{Kind, metric, read_settings, release, slo};
use crate::{
    Connection, Row,
    app::App,
    controllers::notification_channels,
    db::dialect::{EDIT_LOCK, config_column},
    error::{Result, err, invalid, validation},
    json::same,
    middleware::{
        auth::Identity,
        endpoint::{Role, allow},
        extract::{self, Body, Raw},
    },
    models::{name::Name, project::Project},
    oncall,
    time::{display_date, now, stamp},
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

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Rule {
    id: i64,
    project_id: String,
    channel_id: i64,
    name: String,
    rule_type: String,
    config: Value,
    enabled: bool,
    cooldown_minutes: i64,
    severity: String,
    snoozed_until: Option<String>,
    created_by: Option<i64>,
    created_at: String,
    updated_at: String,
    /// Only in lists.
    #[serde(flatten)]
    channel: Option<Channel>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Channel {
    channel_name: String,
    channel_type: String,
}

impl Rule {
    fn read(row: &Row) -> rusqlite::Result<Self> {
        Ok(Self {
            id: row.get("id")?,
            project_id: row.get("project_id")?,
            channel_id: row.get("channel_id")?,
            name: row.get("name")?,
            rule_type: row.get("rule_type")?,
            config: row.get("config")?,
            enabled: row.get("enabled")?,
            cooldown_minutes: row.get("cooldown_minutes")?,
            severity: row.get("severity")?,
            snoozed_until: row
                .get::<_, Option<String>>("snoozed_until")?
                .map(display_date),
            created_by: row.get("created_by")?,
            created_at: display_date(row.get("created_at")?),
            updated_at: display_date(row.get("updated_at")?),
            channel: None,
        })
    }

    fn all(db: &Connection, project: &str) -> Result<Vec<Self>> {
        Ok(db
            .prepare(
                "SELECT r.*,c.name AS channel_name,c.channel_type FROM notification_rules r
                JOIN notification_channels c ON c.id=r.channel_id AND c.project_id=r.project_id
                WHERE r.project_id=? ORDER BY r.created_at DESC,r.id DESC",
            )?
            .query_map([project], |row| {
                let channel = Channel {
                    channel_name: row.get("channel_name")?,
                    channel_type: row.get("channel_type")?,
                };
                Ok(Self {
                    channel: Some(channel),
                    ..Self::read(row)?
                })
            })?
            .collect::<rusqlite::Result<_>>()?)
    }

    /// The rules that watch an objective.
    pub fn watching(db: &Connection, project: &str, slo: i64) -> Result<Vec<Self>> {
        let mut rules = Self::all(db, project)?;
        rules.retain(|rule| rule.slo() == Some(slo));
        Ok(rules)
    }

    fn slo(&self) -> Option<i64> {
        Kind::parse(&self.rule_type).filter(|kind| kind.has_state())?;
        self.config["sloId"].as_i64()
    }

    /// Reads a rule to change it. Until the transaction ends nobody else can.
    fn lock(tx: &Connection, project: &str, id: i64) -> Result<Option<Self>> {
        Ok(tx
            .query_row(
                &format!("SELECT * FROM notification_rules WHERE project_id=? AND id=?{EDIT_LOCK}"),
                params![project, id],
                Self::read,
            )
            .optional()?)
    }

    fn known(tx: &Connection, project: &str, id: i64) -> Result<Self> {
        Self::lock(tx, project, id)?.ok_or_else(|| err(404, "rule not found"))
    }

    /// Resolves the pages the rule opened, and forgets what it was firing about.
    fn reset(&self, tx: &Connection) -> Result<()> {
        let mut tokens = tx
            .prepare("SELECT token FROM notification_rule_firing WHERE rule_id=?")?
            .query_map([self.id], |row| row.get(0))?
            .collect::<rusqlite::Result<Vec<String>>>()?;
        tokens.extend(self.slo().map(slo::token));
        for token in tokens {
            oncall::recover(tx, &self.project_id, self.id, &token)?;
        }
        for table in ["notification_rule_firing", "notification_rule_states"] {
            tx.execute(&format!("DELETE FROM {table} WHERE rule_id=?"), [self.id])?;
        }
        Ok(())
    }

    pub fn remove_with_pages(&self, tx: &Connection) -> Result<()> {
        self.reset(tx)?;
        tx.execute("DELETE FROM notification_rules WHERE id=?", [self.id])?;
        Ok(())
    }

    /// What the server remembers of a rule that was changed or removed is dropped after the commit.
    pub fn forget(&self, app: &App) {
        app.rules.forget(self.id);
    }
}

fn list(State(app): State<Arc<App>>, project: Project) -> Result<Json<Value>> {
    let rules = Rule::all(&*app.read()?, &project.id)?;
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
) -> Result<(StatusCode, Json<Rule>)> {
    let kind = input.check()?;
    let mut db = app.db()?;
    let tx = db.transaction()?;
    input.check_references(&tx, &project.id, kind)?;
    let id = tx.query_row(
        "INSERT INTO notification_rules(project_id,name,channel_id,rule_type,config,severity,
            cooldown_minutes,created_by,created_at,updated_at)
        VALUES(?,?,?,?,?,?,?,?,?,?9) RETURNING id",
        params![
            project.id,
            input.name.as_str(),
            input.channel_id,
            input.rule_type,
            config_column(&input.config),
            input.severity,
            input.cooldown(),
            user.id,
            now()
        ],
        |row| row.get(0),
    )?;
    let rule = Rule::known(&tx, &project.id, id)?;
    tx.commit()?;
    Ok((StatusCode::CREATED, Json(rule)))
}

fn update(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<i64>,
    Body(input): Body<Edit>,
) -> Result<Json<Rule>> {
    let kind = input.check()?;
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let old = Rule::known(&tx, &project.id, id)?;
    input.check_references(&tx, &project.id, kind)?;
    let other = old.rule_type != input.rule_type
        || old.channel_id != input.channel_id
        || !same(&old.config, &input.config);
    if other {
        old.reset(&tx)?;
    }
    tx.execute(
        "UPDATE notification_rules SET name=?,channel_id=?,rule_type=?,config=?,severity=?,
        cooldown_minutes=?,updated_at=? WHERE id=?",
        params![
            input.name.as_str(),
            input.channel_id,
            input.rule_type,
            config_column(&input.config),
            input.severity,
            input.cooldown(),
            now(),
            id
        ],
    )?;
    let rule = Rule::known(&tx, &project.id, id)?;
    tx.commit()?;
    if other {
        rule.forget(&app);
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
    if let Some(rule) = Rule::lock(&tx, &project.id, id)? {
        rule.remove_with_pages(&tx)?;
        tx.commit()?;
        rule.forget(&app);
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
) -> Result<Json<Rule>> {
    let input: Toggle = if body.trim_ascii().is_empty() {
        Toggle::default()
    } else {
        extract::json(&body)?
    };
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let old = Rule::known(&tx, &project.id, id)?;
    let enabled = input.enabled.unwrap_or(!old.enabled);
    if !enabled {
        old.reset(&tx)?;
    }
    tx.execute(
        "UPDATE notification_rules SET enabled=?,updated_at=? WHERE id=?",
        params![enabled, now(), id],
    )?;
    let rule = Rule::known(&tx, &project.id, id)?;
    tx.commit()?;
    if !enabled {
        rule.forget(&app);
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
) -> Result<Json<Rule>> {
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
    Rule::known(&tx, &project.id, id)?;
    tx.execute(
        "UPDATE notification_rules SET snoozed_until=?,updated_at=? WHERE id=?",
        params![until, now(), id],
    )?;
    let rule = Rule::known(&tx, &project.id, id)?;
    tx.commit()?;
    Ok(Json(rule))
}
