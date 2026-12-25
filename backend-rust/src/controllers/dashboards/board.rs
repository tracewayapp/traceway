//! Dashboards as they are stored: an organization owns them, and projects show them.

use rusqlite::{OptionalExtension, params};
use serde::Serialize;

use super::{
    access::{check_member, check_project_writer, check_writer, no_dashboard},
    definition::{Definition, Widget},
};
use crate::{
    Connection, Row,
    controllers::filters,
    error::{Result, internal, validation},
    json::canonical,
    time::{display_date, now},
};

const MAX_NAME: usize = 100;

pub struct Board {
    pub id: i64,
    pub organization: i64,
    pub name: String,
    pub description: String,
    pub template_key: Option<String>,
    pub created_at: String,
    pub updated_at: String,
    pub definition: Definition,
}

/// A dashboard that is not stored yet.
pub struct Draft {
    pub organization: i64,
    pub name: String,
    pub description: String,
    pub template_key: Option<String>,
    pub definition: Definition,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Summary {
    id: i64,
    name: String,
    description: String,
    organization_id: i64,
    template_key: Option<String>,
}

/// A dashboard as a file, which other organizations and servers import.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Export {
    schema_version: i64,
    name: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    description: String,
    widgets: Vec<Widget>,
}

// The Go server stores definitions as bytes, which SQLite keeps as a BLOB.
const COLUMNS: &str = "d.id,d.organization_id,d.name,d.description,d.template_key,d.created_at,
    d.updated_at,CAST(d.definition AS TEXT) AS definition";

pub fn check_name(name: &str) -> Result<String> {
    let name = name.trim();
    if name.is_empty() {
        return Err(validation("Name is required."));
    }
    if name.chars().count() > MAX_NAME {
        return Err(validation("Name must be 100 characters or fewer."));
    }
    Ok(name.to_owned())
}

/// As much of a name as fits.
pub fn cut_name(name: &str) -> String {
    name.trim().chars().take(MAX_NAME).collect()
}

/// The dashboard of an organization with this name, in capitals or not.
pub fn named(db: &Connection, organization: i64, name: &str) -> Result<Option<i64>> {
    let same = filters::same_name(name);
    let dashboards = db
        .prepare("SELECT id,name FROM dashboards WHERE organization_id=? ORDER BY name,id")?
        .query_map([organization], |row| Ok((row.get(0)?, row.get(1)?)))?
        .collect::<rusqlite::Result<Vec<(i64, String)>>>()?;
    let found = dashboards.into_iter().find(|(_, name)| same.is_match(name));
    Ok(found.map(|(id, _)| id))
}

/// `name` with `suffix` as many times as it takes to be free, or none when it gets too long.
pub fn free_name(
    db: &Connection,
    organization: i64,
    name: &str,
    suffix: &str,
) -> Result<Option<String>> {
    let mut name = name.to_owned();
    while named(db, organization, &name)?.is_some() {
        name += suffix;
        if name.chars().count() > MAX_NAME {
            return Ok(None);
        }
    }
    Ok(Some(name))
}

pub fn name_taken() -> crate::error::Error {
    validation("A dashboard with this name already exists.")
}

fn many(db: &Connection, clauses: &str, parameter: &dyn rusqlite::ToSql) -> Result<Vec<Board>> {
    let boards = db
        .prepare(&format!("SELECT {COLUMNS} FROM dashboards d {clauses}"))?
        .query_map([parameter], Board::read)?
        .collect::<rusqlite::Result<_>>()?;
    Ok(boards)
}

impl Board {
    fn read(row: &Row) -> rusqlite::Result<Self> {
        let definition = serde_json::from_str(&row.get::<_, String>("definition")?)
            .map_err(|error| rusqlite::Error::ToSqlConversionFailure(Box::new(error)))?;
        Ok(Self {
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

    pub fn find(db: &Connection, id: i64) -> Result<Option<Self>> {
        let sql = format!("SELECT {COLUMNS} FROM dashboards d WHERE d.id=?");
        Ok(db.query_row(&sql, [id], Self::read).optional()?)
    }

    /// A dashboard the user may see.
    pub fn visible(db: &Connection, id: i64, user: i64) -> Result<Self> {
        let board = Self::find(db, id)?.ok_or_else(no_dashboard)?;
        check_member(db, board.organization, user, no_dashboard)?;
        Ok(board)
    }

    /// A dashboard the user may change.
    pub fn editable(db: &Connection, id: i64, user: i64) -> Result<Self> {
        let board = Self::find(db, id)?.ok_or_else(no_dashboard)?;
        check_writer(db, board.organization, user, no_dashboard)?;
        Ok(board)
    }

    pub fn of_organization(db: &Connection, organization: i64) -> Result<Vec<Self>> {
        many(
            db,
            "WHERE d.organization_id=? ORDER BY d.name,d.id",
            &organization,
        )
    }

    /// The dashboards a project shows, in the order of their tabs.
    pub fn of_project(db: &Connection, project: &str) -> Result<Vec<Self>> {
        many(
            db,
            "JOIN project_dashboards a ON a.dashboard_id=d.id WHERE a.project_id=?
            ORDER BY a.position,a.id",
            &project,
        )
    }

    pub fn summary(self) -> Summary {
        Summary {
            id: self.id,
            name: self.name,
            description: self.description,
            organization_id: self.organization,
            template_key: self.template_key,
        }
    }

    pub fn export(self) -> Export {
        Export {
            schema_version: 1,
            name: self.name,
            description: self.description,
            widgets: self.definition.widgets,
        }
    }

    /// Gives the dashboard another name, which no other of the organization may have.
    pub fn rename(&mut self, db: &Connection, name: &str) -> Result<()> {
        let name = check_name(name)?;
        let other = named(db, self.organization, &name)?;
        if other.is_some_and(|id| id != self.id) {
            return Err(name_taken());
        }
        self.name = name;
        Ok(())
    }

    /// Stores the dashboard. Widgets that are gone leave the homepages that show them.
    pub fn save(&mut self, db: &Connection) -> Result<()> {
        let starred = db
            .prepare(
                "SELECT DISTINCT widget_id FROM starred_dashboard_widgets WHERE dashboard_id=?",
            )?
            .query_map([self.id], |row| row.get(0))?
            .collect::<rusqlite::Result<Vec<String>>>()?;
        for id in starred {
            if !self.definition.widgets.iter().any(|w| w.id == id) {
                db.execute(
                    "DELETE FROM starred_dashboard_widgets WHERE dashboard_id=? AND widget_id=?",
                    params![self.id, id],
                )?;
            }
        }
        self.updated_at = now();
        db.execute(
            "UPDATE dashboards SET name=?,description=?,definition=?,updated_at=? WHERE id=?",
            params![
                self.name,
                self.description,
                canonical(&self.definition).map_err(internal)?,
                self.updated_at,
                self.id
            ],
        )?;
        Ok(())
    }

    /// The projects that show the dashboard.
    pub fn projects(&self, db: &Connection) -> Result<Vec<String>> {
        let projects = db
            .prepare("SELECT project_id FROM project_dashboards WHERE dashboard_id=? ORDER BY id")?
            .query_map([self.id], |row| row.get(0))?
            .collect::<rusqlite::Result<_>>()?;
        Ok(projects)
    }

    pub fn apply<'a>(
        &self,
        db: &Connection,
        user: i64,
        projects: impl IntoIterator<Item = &'a String>,
    ) -> Result<()> {
        for project in projects {
            let ours = db
                .prepare("SELECT 1 FROM projects WHERE id=? AND organization_id=?")?
                .exists(params![project, self.organization])?;
            if !ours {
                return Err(validation(
                    "All projects must belong to the dashboard's organization.",
                ));
            }
            check_project_writer(db, user, project)?;
            self.show(db, project)?;
        }
        Ok(())
    }

    /// Adds the dashboard to a project of its organization, as the last tab.
    pub fn show(&self, db: &Connection, project: &str) -> Result<()> {
        db.execute(
            "INSERT INTO project_dashboards(project_id,dashboard_id,position,created_at)
            VALUES(?,?,(SELECT COALESCE(MAX(position),-1)+1 FROM project_dashboards
                WHERE project_id=?),?)
            ON CONFLICT(project_id,dashboard_id) DO NOTHING",
            params![project, self.id, project, now()],
        )?;
        Ok(())
    }

    /// Shows the dashboard on these projects and no other.
    pub fn apply_only(&self, db: &Connection, user: i64, projects: &[String]) -> Result<()> {
        let current = self.projects(db)?;
        for project in current.iter().filter(|p| !projects.contains(p)) {
            self.withdraw(db, user, project)?;
        }
        self.apply(db, user, projects.iter().filter(|p| !current.contains(p)))
    }

    /// Takes the dashboard off a project.
    pub fn withdraw(&self, db: &Connection, user: i64, project: &str) -> Result<()> {
        check_project_writer(db, user, project)?;
        for table in ["starred_dashboard_widgets", "project_dashboards"] {
            db.execute(
                &format!("DELETE FROM {table} WHERE project_id=? AND dashboard_id=?"),
                params![project, self.id],
            )?;
        }
        Ok(())
    }
}

impl Draft {
    pub fn create(self, db: &Connection, user: Option<i64>) -> Result<Board> {
        let name = check_name(&self.name)?;
        if named(db, self.organization, &name)?.is_some() {
            return Err(name_taken());
        }
        let at = now();
        let id = db.query_row(
            "INSERT INTO dashboards(organization_id,name,description,definition,template_key,
                created_by,created_at,updated_at)
            VALUES(?,?,?,?,?,?,?,?) RETURNING id",
            params![
                self.organization,
                name,
                self.description,
                canonical(&self.definition).map_err(internal)?,
                self.template_key,
                user,
                at,
                at
            ],
            |row| row.get(0),
        )?;
        Ok(Board {
            id,
            organization: self.organization,
            name,
            description: self.description,
            template_key: self.template_key,
            created_at: at.clone(),
            updated_at: at,
            definition: self.definition,
        })
    }
}
