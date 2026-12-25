//! Ready-made dashboards, which an organization installs as its own.

use std::sync::Arc;

use axum::{
    Json,
    extract::{Path, State},
    http::StatusCode,
};
use rusqlite::OptionalExtension;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use uuid::Uuid;

use super::{
    access::{Destination, check_writer, no_organization},
    board::{Board, Draft, Summary, cut_name, named},
    definition::Definition,
    target_project,
};
use crate::{
    Connection, Row,
    app::App,
    controllers::account::Project,
    error::{Result, err, internal, validation},
    middleware::{
        auth::Identity,
        extract::{Body, Query},
    },
};

struct Template {
    key: String,
    name: String,
    description: String,
    category: String,
    definition: String,
}

impl Template {
    fn read(row: &Row) -> rusqlite::Result<Self> {
        Ok(Self {
            key: row.get("key")?,
            name: row.get("name")?,
            description: row.get("description")?,
            category: row.get("category")?,
            definition: row.get("definition")?,
        })
    }

    fn find(db: &Connection, key: &str) -> Result<Self> {
        db.query_row(
            "SELECT key,name,description,category,definition FROM dashboard_templates WHERE key=?",
            [key],
            Self::read,
        )
        .optional()?
        .ok_or_else(|| err(404, "Template not found"))
    }

    fn definition(&self) -> Result<Definition> {
        serde_json::from_str(&self.definition).map_err(internal)
    }

    /// Adds a dashboard with a name that is still free: with `project` in it when the plain one is
    /// taken, and then with a number.
    fn install(
        self,
        db: &Connection,
        organization: i64,
        user: Option<i64>,
        project: &str,
    ) -> Result<Board> {
        let mut name = cut_name(&self.name);
        if !project.is_empty() && named(db, organization, &name)?.is_some() {
            name = cut_name(&format!("{name} · {project}"));
        }
        let stem = name.clone();
        let mut number = 1;
        while named(db, organization, &name)?.is_some() {
            number += 1;
            let suffix = format!(" {number}");
            let kept: String = stem.chars().take(100 - suffix.len()).collect();
            name = kept + &suffix;
        }
        let mut definition = self.definition()?;
        definition.complete()?;
        let draft = Draft {
            organization,
            name,
            description: self.description,
            template_key: Some(self.key),
            definition,
        };
        draft.create(db, user)
    }
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Listed {
    key: String,
    name: String,
    description: String,
    category: String,
    widget_count: usize,
}

pub fn list(State(app): State<Arc<App>>, query: Query) -> Result<Json<Value>> {
    let search = query.text("search").trim().to_lowercase();
    let category = query.text("category").trim();
    let templates = app
        .read()?
        .prepare(
            "SELECT key,name,description,category,definition FROM dashboard_templates
            ORDER BY category,name",
        )?
        .query_map([], Template::read)?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    let templates = templates
        .into_iter()
        .filter(|template| {
            let texts = [
                &template.key,
                &template.name,
                &template.description,
                &template.category,
            ];
            (category.is_empty() || category.eq_ignore_ascii_case(&template.category))
                && texts
                    .iter()
                    .any(|text| text.to_lowercase().contains(&search))
        })
        .map(|template| {
            Ok(Listed {
                widget_count: template.definition()?.widgets.len(),
                key: template.key,
                name: template.name,
                description: template.description,
                category: template.category,
            })
        })
        .collect::<Result<Vec<_>>>()?;
    Ok(Json(json!({"templates": templates})))
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Install {
    organization_id: Option<i64>,
    project_ids: Option<Vec<Uuid>>,
}

pub fn install(
    State(app): State<Arc<App>>,
    user: Identity,
    query: Query,
    Path(key): Path<String>,
    Body(input): Body<Install>,
) -> Result<(StatusCode, Json<Summary>)> {
    let project = target_project(&app, &query, &user)?;
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let template = Template::find(&tx, &key)?;
    let destination = Destination::new(
        &tx,
        user.id,
        input.organization_id,
        input.project_ids,
        project,
    )?;
    let board = template.install(&tx, destination.organization, Some(user.id), "")?;
    board.apply(&tx, user.id, &destination.projects)?;
    tx.commit()?;
    Ok((StatusCode::CREATED, Json(board.summary())))
}

/// The template a project of this framework starts with.
pub fn default_key(framework: &str) -> Option<&'static str> {
    Some(match framework {
        "opentelemetry" => "traceway-otel-agent",
        "gin" | "fiber" | "chi" | "fasthttp" | "stdlib" | "custom" => "golang",
        "react" | "svelte" | "vuejs" | "jquery" => "browser-performance",
        "flutter" => "flutter-performance",
        "react-native" => "react-native-performance",
        "android" | "ios" => "mobile-performance",
        _ => return None,
    })
}

/// Gives a project the dashboards its framework starts with, if there are any.
pub fn populate(
    db: &Connection,
    organization: i64,
    user: i64,
    project: &str,
    name: &str,
    framework: &str,
) -> Result<Vec<Summary>> {
    let Some(key) = default_key(framework) else {
        return Ok(vec![]);
    };
    let board = Template::find(db, key)?.install(db, organization, Some(user), name)?;
    board.apply(db, user, [&project.to_owned()])?;
    Ok(vec![board.summary()])
}

/// Gives a project a dashboard that nobody asked for.
pub fn add(
    db: &Connection,
    organization: i64,
    project: &str,
    project_name: &str,
    key: &str,
) -> Result<()> {
    let board = Template::find(db, key)?.install(db, organization, None, project_name)?;
    board.show(db, project)
}

pub fn populate_defaults(
    State(app): State<Arc<App>>,
    project: Project,
    user: Identity,
) -> Result<(StatusCode, Json<Value>)> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let shows_any = tx
        .prepare("SELECT 1 FROM project_dashboards WHERE project_id=?")?
        .exists([&project.id])?;
    if shows_any {
        return Err(validation("Project already has dashboards."));
    }
    check_writer(&tx, project.org, user.id, no_organization)?;
    let (name, framework): (String, String) = tx.query_row(
        "SELECT name,framework FROM projects WHERE id=?",
        [&project.id],
        |row| Ok((row.get(0)?, row.get(1)?)),
    )?;
    let dashboards = populate(&tx, project.org, user.id, &project.id, &name, &framework)?;
    if dashboards.is_empty() {
        return Err(validation(
            "No default dashboards are available for this project's framework.",
        ));
    }
    tx.commit()?;
    let dashboards = json!({"dashboards": dashboards});
    Ok((StatusCode::CREATED, Json(dashboards)))
}
