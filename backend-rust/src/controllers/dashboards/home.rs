//! How a project shows its dashboards: the order of their tabs, and the widgets on its homepage.

use std::{collections::HashSet, sync::Arc};

use axum::{
    Json,
    extract::{Path, State},
};
use serde::Deserialize;
use serde_json::{Value, json};

use super::widgets::no_widget;
use crate::{
    app::App,
    error::{Result, err, validation},
    middleware::{auth::Identity, extract::Body},
    models::{
        dashboard::{HomeWidget, StarredWidget},
        project::Project,
    },
    repositories::transactional::{
        dashboards, projects,
        starred_dashboard_widgets::{self, NewStar},
    },
    services::dashboards::visible,
    time::now,
};

const SIZES: [&str; 3] = ["sm", "md", "lg"];

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DashboardOrder {
    dashboard_ids: Vec<i64>,
}

pub fn reorder_dashboards(
    State(app): State<Arc<App>>,
    project: Project,
    Body(order): Body<DashboardOrder>,
) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    projects::lock(&tx, &project.id)?;
    let known = dashboards::ids_of_project(&tx, &project.id)?;
    check_order(&known, &order.dashboard_ids, "dashboard")?;
    for (position, id) in order.dashboard_ids.into_iter().enumerate() {
        dashboards::place(&tx, &project.id, id, position)?;
    }
    tx.commit()?;
    Ok(Json(json!({"reordered": true})))
}

#[derive(Deserialize)]
pub struct StarredOrder {
    ids: Vec<i64>,
}

pub fn reorder_starred(
    State(app): State<Arc<App>>,
    project: Project,
    Body(order): Body<StarredOrder>,
) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    projects::lock(&tx, &project.id)?;
    let known = starred_dashboard_widgets::ids_of_project(&tx, &project.id)?;
    check_order(&known, &order.ids, "widget")?;
    for (position, id) in order.ids.into_iter().enumerate() {
        starred_dashboard_widgets::place(&tx, &project.id, id, position)?;
    }
    tx.commit()?;
    Ok(Json(json!({"reordered": true})))
}

/// Refuses an order that does not name everything there is, once.
fn check_order(known: &HashSet<i64>, ids: &[i64], what: &str) -> Result<()> {
    if ids.len() != known.len() || ids.iter().copied().collect::<HashSet<_>>() != *known {
        return Err(validation(&format!(
            "The {what} list is out of date. Please refresh and try again."
        )));
    }
    Ok(())
}

pub fn starred(State(app): State<Arc<App>>, project: Project) -> Result<Json<Vec<HomeWidget>>> {
    let db = app.read()?;
    let mut widgets = starred_dashboard_widgets::of_project(&db, &project.id)?;
    let boards = dashboards::of_project(&db, &project.id)?;
    widgets.retain_mut(|starred| {
        let board = boards.iter().find(|board| board.id == starred.dashboard_id);
        let widget = board
            .and_then(|board| {
                let widgets = &board.definition.widgets;
                widgets.iter().find(|widget| widget.id == starred.widget_id)
            })
            .cloned();
        let shown = widget.is_some();
        if let Some(widget) = widget {
            starred.title = widget.title;
            starred.widget_type = widget.widget_type;
            starred.config = widget.config;
        }
        shown
    });
    Ok(Json(widgets))
}

/// Puts a widget on the project's homepage, or takes it off.
pub fn star(
    State(app): State<Arc<App>>,
    project: Project,
    user: Identity,
    Path((id, widget)): Path<(i64, String)>,
) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    projects::lock(&tx, &project.id)?;
    let board = visible(&tx, id, user.id)?;
    if !dashboards::projects(&tx, board.id)?.contains(&project.id) {
        return Err(err(404, "Dashboard is not applied to this project"));
    }
    let widget = board
        .definition
        .widgets
        .into_iter()
        .find(|w| w.id == widget)
        .ok_or_else(no_widget)?;
    let is_starred = !starred_dashboard_widgets::delete(&tx, &project.id, id, &widget.id)?;
    if is_starred {
        let col_span = widget.config["colSpan"].as_i64();
        let size = widget.config["size"].as_str();
        let new = NewStar {
            project: &project.id,
            dashboard: id,
            widget: &widget.id,
            col_span: col_span.filter(|span| (1..=3).contains(span)).unwrap_or(1),
            size: size.filter(|size| SIZES.contains(size)).unwrap_or("sm"),
        };
        starred_dashboard_widgets::insert(&tx, &new, &now())?;
    }
    tx.commit()?;
    Ok(Json(json!({"id": widget.id, "isStarred": is_starred})))
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Layout {
    col_span: i64,
    size: String,
}

/// Sets how wide and high a widget is on the homepage.
pub fn resize(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<i64>,
    Body(layout): Body<Layout>,
) -> Result<Json<StarredWidget>> {
    if !(1..=3).contains(&layout.col_span) {
        return Err(validation("Width must be between 1 and 3 columns."));
    }
    if !SIZES.contains(&layout.size.as_str()) {
        return Err(validation("Height must be one of: sm, md, lg."));
    }
    let resized = starred_dashboard_widgets::resize(
        &*app.db()?,
        &project.id,
        id,
        layout.col_span,
        &layout.size,
    )?
    .ok_or_else(|| err(404, "Starred widget not found"))?;
    Ok(Json(resized))
}
