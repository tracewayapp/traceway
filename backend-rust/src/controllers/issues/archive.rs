//! Archiving issues, which hides them until they occur again.

use std::sync::Arc;

use axum::{Json, extract::State};
use serde::Deserialize;
use serde_json::{Value, json};

use crate::{
    app::App,
    error::{Result, err, validation},
    middleware::{auth::Identity, extract::Body},
    models::project::Project,
    repositories::{telemetry::issues, transactional::pages},
    time::now,
};

const MAX_ISSUES: usize = 100;

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Change {
    #[serde(default)]
    hashes: Vec<String>,
    /// Whether to resolve the pages these issues opened as well.
    #[serde(default)]
    resolve_pages: bool,
}

impl Change {
    fn check(&self, done: &str) -> Result<()> {
        if self.hashes.is_empty() {
            return Err(err(400, "hashes array is required"));
        }
        if self.hashes.len() > MAX_ISSUES {
            return Err(validation(&format!(
                "a maximum of {MAX_ISSUES} issues can be {done} at once"
            )));
        }
        Ok(())
    }
}

pub fn archive(
    State(app): State<Arc<App>>,
    project: Project,
    user: Identity,
    Body(change): Body<Change>,
) -> Result<Json<Value>> {
    change.check("archived")?;
    let at = now();
    {
        let mut store = app.store()?;
        let transaction = store.transaction()?;
        for hash in &change.hashes {
            issues::archive(&transaction, &project.id, hash, &at)?;
        }
        transaction.commit()?;
    }
    let mut resolved = 0;
    if change.resolve_pages {
        let mut db = app.db()?;
        let transaction = db.transaction()?;
        for hash in &change.hashes {
            resolved += pages::resolve_for_issue(&transaction, &project.id, hash, user.id, &at)?;
        }
        transaction.commit()?;
    }
    Ok(Json(
        json!({"archived": change.hashes.len(), "resolvedPages": resolved}),
    ))
}

pub fn unarchive(
    State(app): State<Arc<App>>,
    project: Project,
    Body(change): Body<Change>,
) -> Result<Json<Value>> {
    change.check("unarchived")?;
    let mut store = app.store()?;
    let transaction = store.transaction()?;
    for hash in &change.hashes {
        issues::unarchive(&transaction, &project.id, hash)?;
    }
    transaction.commit()?;
    Ok(Json(json!({"unarchived": change.hashes.len()})))
}
