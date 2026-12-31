//! Dashboards: what may be stored, who may change it, and which projects show it.

pub mod access;
pub mod definition;
pub mod templates;

use access::{check_member, check_project_writer, check_writer, no_dashboard};

use super::names::same_name;
use crate::{
    Connection,
    error::{Result, validation},
    models::dashboard::{Dashboard, Draft},
    repositories::transactional::{dashboards, projects, starred_dashboard_widgets},
    time::now,
};

const MAX_NAME: usize = 100;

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

/// The dashboard of an organization with this name, in capitals or not. Until the transaction ends, no
/// other server adds one.
pub fn named(db: &Connection, organization: i64, name: &str) -> Result<Option<i64>> {
    dashboards::lock_names(db, organization)?;
    let same = same_name(name);
    let names = dashboards::names(db, organization)?;
    let found = names.into_iter().find(|(_, name)| same.is_match(name));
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

/// A dashboard the user may see.
pub fn visible(db: &Connection, id: i64, user: i64) -> Result<Dashboard> {
    let board = dashboards::find(db, id)?.ok_or_else(no_dashboard)?;
    check_member(db, board.organization, user, no_dashboard)?;
    Ok(board)
}

/// A dashboard the user may change. It is stored as a whole, so whoever else changes one of the
/// organization has to wait until the transaction ends.
pub fn editable(tx: &Connection, id: i64, user: i64) -> Result<Dashboard> {
    let organization = dashboards::find(tx, id)?
        .ok_or_else(no_dashboard)?
        .organization;
    check_writer(tx, organization, user, no_dashboard)?;
    dashboards::lock_names(tx, organization)?;
    dashboards::find(tx, id)?.ok_or_else(no_dashboard)
}

/// Gives the dashboard another name, which no other of the organization may have.
pub fn rename(db: &Connection, board: &mut Dashboard, name: &str) -> Result<()> {
    let name = check_name(name)?;
    let other = named(db, board.organization, &name)?;
    if other.is_some_and(|id| id != board.id) {
        return Err(name_taken());
    }
    board.name = name;
    Ok(())
}

/// Stores the dashboard. Widgets that are gone leave the homepages that show them.
pub fn save(db: &Connection, board: &mut Dashboard) -> Result<()> {
    for id in starred_dashboard_widgets::anywhere(db, board.id)? {
        if !board.definition.widgets.iter().any(|w| w.id == id) {
            starred_dashboard_widgets::delete_everywhere(db, board.id, &id)?;
        }
    }
    board.updated_at = now();
    dashboards::update(db, board)
}

pub fn create(db: &Connection, draft: Draft, user: Option<i64>) -> Result<Dashboard> {
    let name = check_name(&draft.name)?;
    if named(db, draft.organization, &name)?.is_some() {
        return Err(name_taken());
    }
    let at = now();
    let id = dashboards::insert(db, &draft, &name, user, &at)?;
    Ok(Dashboard {
        id,
        organization: draft.organization,
        name,
        description: draft.description,
        template_key: draft.template_key,
        created_at: at.clone(),
        updated_at: at,
        definition: draft.definition,
    })
}

pub fn apply<'a>(
    db: &Connection,
    board: &Dashboard,
    user: i64,
    projects: impl IntoIterator<Item = &'a String>,
) -> Result<()> {
    for project in projects {
        if !projects::is_of(db, project, board.organization)? {
            return Err(validation(
                "All projects must belong to the dashboard's organization.",
            ));
        }
        check_project_writer(db, user, project)?;
        dashboards::apply(db, board.id, project, &now())?;
    }
    Ok(())
}

/// Shows the dashboard on these projects and no other.
pub fn apply_only(
    db: &Connection,
    board: &Dashboard,
    user: i64,
    projects: &[String],
) -> Result<()> {
    let current = dashboards::projects(db, board.id)?;
    for project in current.iter().filter(|p| !projects.contains(p)) {
        withdraw(db, board, user, project)?;
    }
    apply(
        db,
        board,
        user,
        projects.iter().filter(|p| !current.contains(p)),
    )
}

/// Takes the dashboard off a project.
pub fn withdraw(db: &Connection, board: &Dashboard, user: i64, project: &str) -> Result<()> {
    check_project_writer(db, user, project)?;
    dashboards::withdraw(db, board.id, project)
}
