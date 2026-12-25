//! Dashboards as they are stored: an organization owns them, and projects show them.

use std::collections::HashSet;

use rusqlite::{OptionalExtension, params};

use crate::{
    Connection, Row,
    db::dialect::{take_turn, time_column},
    error::{Result, internal},
    json::canonical,
    models::{
        dashboard::{Dashboard, Draft},
        server::AgentProject,
    },
    time::display_date,
};

// The Go server stores definitions as bytes, which SQLite keeps as a BLOB.
const COLUMNS: &str = "d.id,d.organization_id,d.name,d.description,d.template_key,d.created_at,
    d.updated_at,CAST(d.definition AS TEXT) AS definition";

fn read(row: &Row) -> rusqlite::Result<Dashboard> {
    let definition = serde_json::from_str(&row.get::<_, String>("definition")?)
        .map_err(|error| rusqlite::Error::ToSqlConversionFailure(Box::new(error)))?;
    Ok(Dashboard {
        id: row.get("id")?,
        organization: row.get("organization_id")?,
        name: row.get("name")?,
        description: row.get("description")?,
        template_key: row.get("template_key")?,
        created_at: display_date(row.get("created_at")?),
        updated_at: display_date(row.get("updated_at")?),
        definition,
    })
}

fn many(db: &Connection, clauses: &str, parameter: &dyn rusqlite::ToSql) -> Result<Vec<Dashboard>> {
    let dashboards = db
        .prepare(&format!("SELECT {COLUMNS} FROM dashboards d {clauses}"))?
        .query_map([parameter], read)?
        .collect::<rusqlite::Result<_>>()?;
    Ok(dashboards)
}

pub fn find(db: &Connection, id: i64) -> Result<Option<Dashboard>> {
    let sql = format!("SELECT {COLUMNS} FROM dashboards d WHERE d.id=?");
    Ok(db.query_row(&sql, [id], read).optional()?)
}

pub fn of_organization(db: &Connection, organization: i64) -> Result<Vec<Dashboard>> {
    many(
        db,
        "WHERE d.organization_id=? ORDER BY d.name,d.id",
        &organization,
    )
}

/// The dashboards a project shows, in the order of their tabs.
pub fn of_project(db: &Connection, project: &str) -> Result<Vec<Dashboard>> {
    many(
        db,
        "JOIN project_dashboards a ON a.dashboard_id=d.id WHERE a.project_id=?
            ORDER BY a.position,a.id",
        &project,
    )
}

/// Before a name is chosen: waits until no other server is choosing one in the organization. Go takes
/// the same lock.
pub fn lock_names(tx: &Connection, organization: i64) -> Result<()> {
    let lock = "SELECT pg_advisory_xact_lock(824738,?)";
    Ok(take_turn(tx, lock, &[organization])?)
}

/// The ids and names of an organization's dashboards.
pub fn names(db: &Connection, organization: i64) -> Result<Vec<(i64, String)>> {
    let names = db
        .prepare("SELECT id,name FROM dashboards WHERE organization_id=? ORDER BY name,id")?
        .query_map([organization], |row| Ok((row.get(0)?, row.get(1)?)))?
        .collect::<rusqlite::Result<_>>()?;
    Ok(names)
}

/// Stores a dashboard and returns its id.
pub fn insert(
    db: &Connection,
    new: &Draft,
    name: &str,
    created_by: Option<i64>,
    at: &str,
) -> Result<i64> {
    let id = db.query_row(
        "INSERT INTO dashboards(organization_id,name,description,definition,template_key,
                created_by,created_at,updated_at)
            VALUES(?,?,?,?,?,?,?,?) RETURNING id",
        params![
            new.organization,
            name,
            new.description,
            canonical(&new.definition).map_err(internal)?,
            new.template_key,
            created_by,
            time_column(at),
            time_column(at)
        ],
        |row| row.get(0),
    )?;
    Ok(id)
}

pub fn update(db: &Connection, dashboard: &Dashboard) -> Result<()> {
    db.execute(
        "UPDATE dashboards SET name=?,description=?,definition=?,updated_at=? WHERE id=?",
        params![
            dashboard.name,
            dashboard.description,
            canonical(&dashboard.definition).map_err(internal)?,
            time_column(&dashboard.updated_at),
            dashboard.id
        ],
    )?;
    Ok(())
}

pub fn delete(db: &Connection, id: i64) -> Result<()> {
    db.execute("DELETE FROM dashboards WHERE id=?", [id])?;
    Ok(())
}

/// The projects that show the dashboard.
pub fn projects(db: &Connection, id: i64) -> Result<Vec<String>> {
    let projects = db
        .prepare("SELECT project_id FROM project_dashboards WHERE dashboard_id=? ORDER BY id")?
        .query_map([id], |row| row.get(0))?
        .collect::<rusqlite::Result<_>>()?;
    Ok(projects)
}

/// Whether the project shows this dashboard.
pub fn is_applied(db: &Connection, id: i64, project: &str) -> Result<bool> {
    Ok(db
        .prepare("SELECT 1 FROM project_dashboards WHERE dashboard_id=? AND project_id=?")?
        .exists(params![id, project])?)
}

/// Whether the project shows any dashboard.
pub fn any_applied(db: &Connection, project: &str) -> Result<bool> {
    Ok(db
        .prepare("SELECT 1 FROM project_dashboards WHERE project_id=?")?
        .exists([project])?)
}

/// Adds the dashboard to a project of its organization, as the last tab.
pub fn apply(db: &Connection, id: i64, project: &str, at: &str) -> Result<()> {
    db.execute(
        "INSERT INTO project_dashboards(project_id,dashboard_id,position,created_at)
            VALUES(?,?,(SELECT COALESCE(MAX(position),-1)+1 FROM project_dashboards
                WHERE project_id=?),?)
            ON CONFLICT(project_id,dashboard_id) DO NOTHING",
        params![project, id, project, time_column(at)],
    )?;
    Ok(())
}

/// Takes the dashboard off a project, and its widgets off the homepage.
pub fn withdraw(db: &Connection, id: i64, project: &str) -> Result<()> {
    for table in ["starred_dashboard_widgets", "project_dashboards"] {
        db.execute(
            &format!("DELETE FROM {table} WHERE project_id=? AND dashboard_id=?"),
            params![project, id],
        )?;
    }
    Ok(())
}

pub fn ids_of_project(db: &Connection, project: &str) -> Result<HashSet<i64>> {
    let ids = db
        .prepare("SELECT dashboard_id FROM project_dashboards WHERE project_id=?")?
        .query_map([project], |row| row.get(0))?
        .collect::<rusqlite::Result<_>>()?;
    Ok(ids)
}

/// Puts the dashboard's tab at `position` among those of the project.
pub fn place(db: &Connection, project: &str, id: i64, position: usize) -> Result<()> {
    db.execute(
        "UPDATE project_dashboards SET position=? WHERE project_id=? AND dashboard_id=?",
        params![position as i64, project, id],
    )?;
    Ok(())
}

/// The projects of an organization, and which dashboard each has for the OpenTelemetry agent.
pub fn agent_projects(db: &Connection, organization: i64) -> rusqlite::Result<Vec<AgentProject>> {
    let mut statement = db.prepare(
        "SELECT p.id,p.name,(SELECT d.id FROM dashboards d JOIN project_dashboards a ON d.id=a.dashboard_id
            WHERE a.project_id=p.id AND d.template_key='traceway-otel-agent' ORDER BY a.position,d.id LIMIT 1)
        FROM projects p WHERE p.organization_id=? ORDER BY p.name",
    )?;
    let projects = statement.query_map([organization], |row| {
        Ok(AgentProject {
            id: row.get(0)?,
            name: row.get(1)?,
            dashboard: row.get(2)?,
        })
    })?;
    projects.collect()
}
