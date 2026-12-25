//! Creating a project with everything a new one has.

use uuid::Uuid;

use crate::{
    Connection,
    db::peers::changed,
    error::{Result, validation},
    models::project::Framework,
    repositories::transactional::projects::{self, NewProject},
    services::dashboards::templates,
    time::now,
};

/// Adds a project with new tokens and the dashboards of its framework, and returns its id.
pub fn create(
    db: &Connection,
    organization: i64,
    name: &str,
    framework: Framework,
    creator: i64,
) -> Result<String> {
    let id = Uuid::new_v4().to_string();
    let new = NewProject {
        id: &id,
        name,
        framework: framework.name(),
        token: &new_token(),
        organization,
        source_map_token: framework.uploads_symbols().then(new_token),
    };
    projects::insert(db, &new, &now())?;
    changed(db, "project_cache_changed", &id)?;
    templates::populate(db, organization, creator, &id, name, framework.name())?;
    Ok(id)
}

pub fn new_token() -> String {
    Uuid::new_v4().simple().to_string()
}

pub fn check_name(name: &str) -> Result<()> {
    if !(1..=100).contains(&name.chars().count()) {
        return Err(validation(
            "Project name must be between 1 and 100 characters",
        ));
    }
    if !name
        .chars()
        .all(|c| c.is_ascii_alphanumeric() || c.is_ascii_whitespace() || matches!(c, '-' | '_'))
    {
        return Err(validation(
            "Project name can only contain letters, numbers, spaces, hyphens, and underscores",
        ));
    }
    Ok(())
}
