//! What one client gets: the rules and captures that match its attributes, put together.

use std::{collections::HashMap, sync::Arc};

use axum::{Json, extract::State};
use chrono::SecondsFormat;
use serde::{Deserialize, Serialize, de::DeserializeOwned};
use serde_json::{Value, json, value::RawValue};
use uuid::Uuid;

use super::{
    captures::Capture,
    check,
    conditions::Conditions,
    heartbeat,
    rules::Rule,
    settings::{ClientCapture, ClientSettings, Settings, overlay},
};
use crate::{
    Connection,
    app::App,
    controllers::account::Project,
    error::{Result, internal, validation},
    ext::{self, Permission},
    json::canonical,
    middleware::{auth, extract::Body},
    time::date,
};

/// A client under a capture polls more often, to see it end.
const CAPTURE_HEARTBEAT: u64 = 60;

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Evaluation {
    config_hash: String,
    pub heartbeat_interval_seconds: u64,
    pub matched_captures: Vec<String>,
    matched_rules: Vec<MatchedRule>,
    /// The document as the client gets it, which it acknowledges by the hash of its bytes.
    pub settings: Box<RawValue>,
}

#[derive(Serialize)]
struct MatchedRule {
    id: i64,
    name: String,
}

pub fn evaluate(
    db: &Connection,
    project: &str,
    attributes: &HashMap<String, String>,
    instance: &Uuid,
    allowed: Permission,
) -> Result<Evaluation> {
    let mut matched_rules = vec![];
    let mut merged = json!({"schemaVersion": 1});
    for rule in Rule::of(db, project)?.into_iter().filter(|r| r.enabled) {
        let meant = stored::<Conditions>(&rule.conditions).is_some_and(|conditions| {
            conditions.match_client(attributes, instance, &format!("rule:{}", rule.id))
        });
        if meant && stored::<Settings>(&rule.settings).is_some() {
            overlay(&mut merged, rule.settings);
            matched_rules.push(MatchedRule {
                id: rule.id,
                name: rule.name,
            });
        }
    }
    let merged = serde_json::from_value(merged).map_err(internal)?;
    let mut settings = ClientSettings::new(merged, allowed);
    for capture in Capture::of(db, project)?.into_iter().filter(|c| c.active) {
        let meant = stored::<Conditions>(&capture.conditions)
            .is_some_and(|conditions| conditions.match_client(attributes, instance, &capture.id));
        if let Some(actions) = stored(&capture.actions).filter(|_| meant) {
            let until = date(&capture.expires_at)?;
            settings.captures.push(ClientCapture {
                id: capture.id,
                until: until.to_rfc3339_opts(SecondsFormat::Secs, true),
                actions,
            });
        }
    }
    let matched_captures: Vec<_> = settings.captures.iter().map(|c| c.id.clone()).collect();
    let document = canonical(&settings).map_err(internal)?;
    Ok(Evaluation {
        config_hash: auth::hash(&document),
        heartbeat_interval_seconds: if matched_captures.is_empty() {
            heartbeat()
        } else {
            CAPTURE_HEARTBEAT
        },
        matched_captures,
        matched_rules,
        settings: RawValue::from_string(document).map_err(internal)?,
    })
}

/// A stored document, unless a newer server wrote it with fields this one does not know: clients
/// then go without the rule rather than with a part of it.
fn stored<T: DeserializeOwned>(document: &Value) -> Option<T> {
    T::deserialize(document).ok()
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Preview {
    attributes: HashMap<String, String>,
    instance_uid: String,
}

/// The document a client with these attributes would get.
pub fn preview(
    State(app): State<Arc<App>>,
    project: Project,
    Body(input): Body<Preview>,
) -> Result<Json<Evaluation>> {
    let instance = match input.instance_uid.as_str() {
        "" => Uuid::nil(),
        uid => Uuid::parse_str(uid).map_err(|_| validation("instanceUid must be a UUID"))?,
    };
    let mut attributes = input.attributes;
    attributes.retain(|_, value| !value.is_empty());
    if !input.instance_uid.is_empty() {
        attributes
            .entry("service.instance.id".into())
            .or_insert(input.instance_uid);
    }
    // Asked before the database is taken, which an extension may need to answer.
    let allowed = ext::permission(Some(project.org));
    let db = app.read()?;
    check(&db, &project.id)?;
    evaluate(&db, &project.id, &attributes, &instance, allowed).map(Json)
}
