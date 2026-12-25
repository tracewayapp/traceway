//! Importing dashboards that Grafana exported, as far as Traceway has something like their panels.

mod fallback;
mod panel;
mod tempo;
mod variables;

use std::sync::Arc;

use axum::{Json, extract::State, http::StatusCode};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use uuid::Uuid;

use crate::controllers::dashboards::{
    access::Destination,
    board::{Draft, Summary, cut_name, free_name, name_taken},
    definition::Definition,
    open_project,
};
use crate::{
    app::App,
    error::{Error, Result, validation},
    middleware::{
        auth::Identity,
        extract::{Body, Query},
    },
};
use panel::Converter;

const MAX_QUERY: usize = 16384;

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Import {
    organization_id: Option<i64>,
    apply_to_project_ids: Option<Vec<Uuid>>,
    grafana: Value,
}

#[derive(Serialize)]
pub struct Imported {
    dashboard: Summary,
    /// What the dashboard lost on the way.
    warnings: Vec<String>,
}

pub fn import(
    State(app): State<Arc<App>>,
    user: Identity,
    query: Query,
    Body(input): Body<Import>,
) -> Result<(StatusCode, Json<Imported>)> {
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
    let exported = dashboard(&input.grafana)?;
    let (definition, warnings) = convert(exported)?;
    let name = match cut_name(text(exported, "title")).as_str() {
        "" => "Imported dashboard".to_owned(),
        title => title.to_owned(),
    };
    let organization = destination.organization;
    let draft = Draft {
        organization,
        name: free_name(&tx, organization, &name, " (imported)")?.ok_or_else(name_taken)?,
        description: text(exported, "description").trim().to_owned(),
        template_key: None,
        definition,
    };
    let board = draft.create(&tx, Some(user.id))?;
    board.apply(&tx, user.id, &destination.projects)?;
    tx.commit()?;
    let imported = Imported {
        dashboard: board.summary(),
        warnings,
    };
    Ok((StatusCode::CREATED, Json(imported)))
}

fn text<'a>(value: &'a Value, key: &str) -> &'a str {
    value[key].as_str().unwrap_or_default()
}

/// The dashboard in a file: Grafana's API and its newer versions put it into another object.
fn dashboard(file: &Value) -> Result<&Value> {
    let is_resource = file["kind"] == "Dashboard" && file["spec"].is_object();
    let dashboard = match &file["dashboard"] {
        Value::Null if is_resource => &file["spec"],
        Value::Null => file,
        wrapped => wrapped,
    };
    let panels = &dashboard["panels"];
    if !dashboard.is_object() || !(panels.is_null() || panels.is_array()) {
        return Err(validation(
            "The file is not a valid Grafana dashboard export.",
        ));
    }
    Ok(dashboard)
}

fn convert(exported: &Value) -> Result<(Definition, Vec<String>)> {
    let mut converter = Converter::new(exported);
    let panels = flatten(&exported["panels"]);
    if panels.is_empty() {
        converter
            .warnings
            .push("No panels found. Export the dashboard in Grafana’s Classic JSON format.".into());
    }
    let mut widgets = vec![];
    for panel in panels {
        widgets.extend(converter.panel(panel)?);
    }
    let warnings = converter.warnings;
    let refused = |message: &str| {
        let body = json!({"error": message, "warnings": warnings});
        Error::json(StatusCode::UNPROCESSABLE_ENTITY, body)
    };
    if widgets.is_empty() {
        return Err(refused(
            "No panels could be converted from this Grafana dashboard.",
        ));
    }
    let mut definition = Definition::new(widgets);
    definition.check().map_err(|error| match error.status() {
        422 => refused(error.message()),
        _ => error,
    })?;
    Ok((definition, warnings))
}

/// The panels of a dashboard, those of its collapsed rows included.
fn flatten(panels: &Value) -> Vec<&Value> {
    let panels = panels.as_array().into_iter().flatten();
    panels
        .flat_map(|panel| match text(panel, "type") {
            "row" => flatten(&panel["panels"]),
            _ => vec![panel],
        })
        .collect()
}
