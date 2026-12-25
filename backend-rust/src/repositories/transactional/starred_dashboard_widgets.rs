//! The widgets on the homepages of projects.

use std::collections::HashSet;

use rusqlite::{OptionalExtension, params};
use serde_json::Value;

use crate::{
    Connection,
    db::dialect::time_column,
    error::Result,
    models::dashboard::{HomeWidget, StarredWidget},
    time::display_date,
};

/// The widgets on the project's homepage in their order. What each shows is up to its dashboard.
pub fn of_project(db: &Connection, project: &str) -> Result<Vec<HomeWidget>> {
    let widgets = db
        .prepare(
            "SELECT id,dashboard_id,widget_id,position,col_span,size FROM starred_dashboard_widgets
            WHERE project_id=? ORDER BY position,id",
        )?
        .query_map([project], |row| {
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
        .collect::<rusqlite::Result<_>>()?;
    Ok(widgets)
}

/// The widgets of a dashboard that the project shows on its homepage.
pub fn of_dashboard(db: &Connection, dashboard: i64, project: &str) -> Result<HashSet<String>> {
    let starred = db
        .prepare(
            "SELECT widget_id FROM starred_dashboard_widgets WHERE dashboard_id=? AND project_id=?",
        )?
        .query_map(params![dashboard, project], |row| row.get(0))?
        .collect::<rusqlite::Result<_>>()?;
    Ok(starred)
}

/// The widgets of a dashboard that any homepage shows.
pub fn anywhere(db: &Connection, dashboard: i64) -> Result<Vec<String>> {
    let starred = db
        .prepare("SELECT DISTINCT widget_id FROM starred_dashboard_widgets WHERE dashboard_id=?")?
        .query_map([dashboard], |row| row.get(0))?
        .collect::<rusqlite::Result<_>>()?;
    Ok(starred)
}

/// Takes a widget off every homepage.
pub fn delete_everywhere(db: &Connection, dashboard: i64, widget: &str) -> Result<()> {
    db.execute(
        "DELETE FROM starred_dashboard_widgets WHERE dashboard_id=? AND widget_id=?",
        params![dashboard, widget],
    )?;
    Ok(())
}

/// Takes a widget off the project's homepage, and says whether it was there.
pub fn delete(db: &Connection, project: &str, dashboard: i64, widget: &str) -> Result<bool> {
    let removed = db.execute(
        "DELETE FROM starred_dashboard_widgets WHERE project_id=? AND dashboard_id=? AND widget_id=?",
        params![project, dashboard, widget],
    )?;
    Ok(removed != 0)
}

/// Where a widget goes that is put on a homepage.
pub struct NewStar<'a> {
    pub project: &'a str,
    pub dashboard: i64,
    pub widget: &'a str,
    pub col_span: i64,
    pub size: &'a str,
}

/// Puts a widget on the project's homepage, after the others.
pub fn insert(db: &Connection, new: &NewStar, at: &str) -> Result<()> {
    db.execute(
        "INSERT INTO starred_dashboard_widgets(project_id,dashboard_id,widget_id,position,
                col_span,size,created_at)
            VALUES(?,?,?,(SELECT COALESCE(MAX(position),-1)+1 FROM starred_dashboard_widgets
                WHERE project_id=?),?,?,?)",
        params![
            new.project,
            new.dashboard,
            new.widget,
            new.project,
            new.col_span,
            new.size,
            time_column(at)
        ],
    )?;
    Ok(())
}

/// The ids of what the project's homepage shows of the dashboards it has.
pub fn ids_of_project(db: &Connection, project: &str) -> Result<HashSet<i64>> {
    let ids = db
        .prepare(
            "SELECT s.id FROM starred_dashboard_widgets s JOIN project_dashboards d
            ON d.dashboard_id=s.dashboard_id AND d.project_id=s.project_id
        WHERE s.project_id=?",
        )?
        .query_map([project], |row| row.get(0))?
        .collect::<rusqlite::Result<_>>()?;
    Ok(ids)
}

/// Puts a widget at `position` on the project's homepage.
pub fn place(db: &Connection, project: &str, id: i64, position: usize) -> Result<()> {
    db.execute(
        "UPDATE starred_dashboard_widgets SET position=? WHERE project_id=? AND id=?",
        params![position as i64, project, id],
    )?;
    Ok(())
}

/// Sets how wide and high a widget is on the homepage.
pub fn resize(
    db: &Connection,
    project: &str,
    id: i64,
    col_span: i64,
    size: &str,
) -> Result<Option<StarredWidget>> {
    let resized = db
        .query_row(
            "UPDATE starred_dashboard_widgets SET size=?,col_span=? WHERE id=? AND project_id=?
            RETURNING id,project_id,dashboard_id,widget_id,position,col_span,size,created_at",
            params![size, col_span, id, project],
            |row| {
                Ok(StarredWidget {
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
        .optional()?;
    Ok(resized)
}
