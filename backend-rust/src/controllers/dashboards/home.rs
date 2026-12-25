//! How a project shows its dashboards: the order of their tabs, and the widgets on its homepage.

use std::{collections::HashSet, sync::Arc};

use axum::{
    Json,
    extract::{Path, State},
};
use rusqlite::{OptionalExtension, params};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

use super::{board::Board, widgets::no_widget};
use crate::{
    Connection,
    app::App,
    controllers::account::Project,
    error::{Result, err, validation},
    middleware::{auth::Identity, extract::Body},
    time::{display_date, now},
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
    check_order(
        &tx,
        &project,
        &order.dashboard_ids,
        "SELECT dashboard_id FROM project_dashboards WHERE project_id=?",
        "dashboard",
    )?;
    for (position, id) in order.dashboard_ids.into_iter().enumerate() {
        tx.execute(
            "UPDATE project_dashboards SET position=? WHERE project_id=? AND dashboard_id=?",
            params![position as i64, project.id, id],
        )?;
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
    check_order(
        &tx,
        &project,
        &order.ids,
        "SELECT s.id FROM starred_dashboard_widgets s JOIN project_dashboards d
            ON d.dashboard_id=s.dashboard_id AND d.project_id=s.project_id
        WHERE s.project_id=?",
        "widget",
    )?;
    for (position, id) in order.ids.into_iter().enumerate() {
        tx.execute(
            "UPDATE starred_dashboard_widgets SET position=? WHERE project_id=? AND id=?",
            params![position as i64, project.id, id],
        )?;
    }
    tx.commit()?;
    Ok(Json(json!({"reordered": true})))
}

/// Refuses an order that does not name everything there is, once.
fn check_order(
    db: &Connection,
    project: &Project,
    ids: &[i64],
    select: &str,
    what: &str,
) -> Result<()> {
    let known = db
        .prepare(select)?
        .query_map([&project.id], |row| row.get(0))?
        .collect::<rusqlite::Result<HashSet<i64>>>()?;
    if ids.len() != known.len() || ids.iter().copied().collect::<HashSet<_>>() != known {
        return Err(validation(&format!(
            "The {what} list is out of date. Please refresh and try again."
        )));
    }
    Ok(())
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct HomeWidget {
    id: i64,
    dashboard_id: i64,
    widget_id: String,
    title: String,
    widget_type: String,
    config: Value,
    home_position: i64,
    home_col_span: i64,
    home_size: String,
}

pub fn starred(State(app): State<Arc<App>>, project: Project) -> Result<Json<Vec<HomeWidget>>> {
    let db = app.read()?;
    let mut widgets = db
        .prepare(
            "SELECT id,dashboard_id,widget_id,position,col_span,size FROM starred_dashboard_widgets
            WHERE project_id=? ORDER BY position,id",
        )?
        .query_map([&project.id], |row| {
            Ok(HomeWidget {
                id: row.get("id")?,
                dashboard_id: row.get("dashboard_id")?,
                widget_id: row.get("widget_id")?,
                title: String::new(),
                widget_type: String::new(),
                config: Value::Null,
                home_position: row.get("position")?,
                home_col_span: row.get("col_span")?,
                home_size: row.get("size")?,
            })
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    let boards = Board::of_project(&db, &project.id)?;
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
    let board = Board::visible(&tx, id, user.id)?;
    if !board.projects(&tx)?.contains(&project.id) {
        return Err(err(404, "Dashboard is not applied to this project"));
    }
    let widget = board
        .definition
        .widgets
        .into_iter()
        .find(|w| w.id == widget)
        .ok_or_else(no_widget)?;
    let removed = tx.execute(
        "DELETE FROM starred_dashboard_widgets WHERE project_id=? AND dashboard_id=? AND widget_id=?",
        params![project.id, id, widget.id],
    )?;
    let is_starred = removed == 0;
    if is_starred {
        let col_span = widget.config["colSpan"].as_i64();
        let size = widget.config["size"].as_str();
        tx.execute(
            "INSERT INTO starred_dashboard_widgets(project_id,dashboard_id,widget_id,position,
                col_span,size,created_at)
            VALUES(?,?,?,(SELECT COALESCE(MAX(position),-1)+1 FROM starred_dashboard_widgets
                WHERE project_id=?),?,?,?)",
            params![
                project.id,
                id,
                widget.id,
                project.id,
                col_span.filter(|span| (1..=3).contains(span)).unwrap_or(1),
                size.filter(|size| SIZES.contains(size)).unwrap_or("sm"),
                now()
            ],
        )?;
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

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Resized {
    id: i64,
    project_id: String,
    dashboard_id: i64,
    widget_id: String,
    position: i64,
    col_span: i64,
    size: String,
    created_at: String,
}

/// Sets how wide and high a widget is on the homepage.
pub fn resize(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<i64>,
    Body(layout): Body<Layout>,
) -> Result<Json<Resized>> {
    if !(1..=3).contains(&layout.col_span) {
        return Err(validation("Width must be between 1 and 3 columns."));
    }
    if !SIZES.contains(&layout.size.as_str()) {
        return Err(validation("Height must be one of: sm, md, lg."));
    }
    let resized = app
        .db()?
        .query_row(
            "UPDATE starred_dashboard_widgets SET size=?,col_span=? WHERE id=? AND project_id=?
            RETURNING id,project_id,dashboard_id,widget_id,position,col_span,size,created_at",
            params![layout.size, layout.col_span, id, project.id],
            |row| {
                Ok(Resized {
                    id: row.get("id")?,
                    project_id: row.get("project_id")?,
                    dashboard_id: row.get("dashboard_id")?,
                    widget_id: row.get("widget_id")?,
                    position: row.get("position")?,
                    col_span: row.get("col_span")?,
                    size: row.get("size")?,
                    created_at: display_date(row.get("created_at")?),
                })
            },
        )
        .optional()?
        .ok_or_else(|| err(404, "Starred widget not found"))?;
    Ok(Json(resized))
}
