//! Importing dashboards from files that this or another server exported.

use std::sync::Arc;

use axum::{Json, extract::State, http::StatusCode};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use uuid::Uuid;

use super::open_project;
use crate::{
    Connection,
    app::App,
    error::{Error, Result, validation},
    json::or_default,
    middleware::{
        auth::Identity,
        extract::{Body, Query},
    },
    models::dashboard::{Dashboard, Definition, Draft, Summary, Widget},
    repositories::transactional,
    services::dashboards::{
        self,
        access::{Destination, no_dashboard},
        check_name,
        definition::check_version,
        free_name, named,
    },
};

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Import {
    organization_id: Option<i64>,
    apply_to_project_ids: Option<Vec<Uuid>>,
    #[serde(default)]
    mode: String,
    /// One exported dashboard, or all of an organization.
    data: Value,
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Document {
    #[serde(deserialize_with = "or_default")]
    schema_version: i64,
    #[serde(deserialize_with = "or_default")]
    name: String,
    #[serde(deserialize_with = "or_default")]
    description: String,
    #[serde(deserialize_with = "or_default")]
    widgets: Vec<Widget>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Bundle {
    #[serde(default, deserialize_with = "or_default")]
    schema_version: i64,
    dashboards: Vec<Document>,
}

fn documents(data: Value) -> Result<Vec<Document>> {
    let broken = |_| validation("The file is not valid dashboard JSON.");
    let is_bundle = data["dashboards"].as_array().is_some_and(|d| !d.is_empty());
    if is_bundle {
        let bundle: Bundle = serde_json::from_value(data).map_err(broken)?;
        check_version(bundle.schema_version)?;
        return Ok(bundle.dashboards);
    }
    let document: Document = serde_json::from_value(data).map_err(broken)?;
    if document.widgets.is_empty() && document.name.trim().is_empty() {
        return Err(validation("The file contains no dashboards."));
    }
    Ok(vec![document])
}

#[derive(Serialize)]
pub struct Imported {
    created: usize,
    dashboards: Vec<Summary>,
    updated: usize,
}

pub fn import(
    State(app): State<Arc<App>>,
    user: Identity,
    query: Query,
    Body(input): Body<Import>,
) -> Result<(StatusCode, Json<Imported>)> {
    let upsert = match input.mode.as_str() {
        "" | "create" => false,
        "upsert" => true,
        _ => return Err(validation("mode must be \"create\" or \"upsert\".")),
    };
    let documents = documents(input.data)?;
    let elsewhere = input.organization_id.is_some() || input.apply_to_project_ids.is_some();
    if user.kind != "session" && elsewhere {
        return Err(validation(
            "Agent imports use the selected project's organization and apply only to that project; omit organizationId and applyToProjectIds.",
        ));
    }
    let project = open_project(&app, &query, &user)?;
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let destination = Destination::new(
        &tx,
        user.id,
        input.organization_id,
        input.apply_to_project_ids,
        project,
    )?;
    let total = documents.len();
    let mut updated = 0;
    let mut dashboards = vec![];
    for (index, document) in documents.into_iter().enumerate() {
        let draft = document.draft(destination.organization, index + 1)?;
        let existing = if upsert {
            named(&tx, destination.organization, &draft.name)?
        } else {
            None
        };
        let board = match existing {
            Some(id) => {
                updated += 1;
                replace(&tx, id, draft)?
            }
            None => add(&tx, user.id, draft)?,
        };
        dashboards::apply(&tx, &board, user.id, &destination.projects)?;
        dashboards.push(board.summary());
    }
    tx.commit()?;
    let imported = Imported {
        created: total - updated,
        dashboards,
        updated,
    };
    Ok((StatusCode::CREATED, Json(imported)))
}

impl Document {
    /// The dashboard this describes, which is the file's `number`th.
    fn draft(self, organization: i64, number: usize) -> Result<Draft> {
        let refused = |which: String, error: Error| {
            validation(&format!("Dashboard {which}: {}", error.message()))
        };
        let numbered = |error| refused(number.to_string(), error);
        check_version(self.schema_version).map_err(numbered)?;
        let name = check_name(&self.name).map_err(numbered)?;
        let mut definition = Definition::new(self.widgets);
        definition
            .check()
            .map_err(|error| refused(format!("{name:?}"), error))?;
        Ok(Draft {
            organization,
            name,
            description: self.description,
            template_key: None,
            definition,
        })
    }
}

fn replace(db: &Connection, id: i64, draft: Draft) -> Result<Dashboard> {
    let mut board = transactional::dashboards::find(db, id)?.ok_or_else(no_dashboard)?;
    board.description = draft.description;
    board.definition = draft.definition;
    dashboards::save(db, &mut board)?;
    Ok(board)
}

fn add(db: &Connection, user: i64, mut draft: Draft) -> Result<Dashboard> {
    draft.name =
        free_name(db, draft.organization, &draft.name, " (imported)")?.ok_or_else(|| {
            validation(&format!(
                "A dashboard named {:?} already exists.",
                draft.name
            ))
        })?;
    dashboards::create(db, draft, Some(user))
}
