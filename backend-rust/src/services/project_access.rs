//! Which project a request is about.

use uuid::Uuid;

use crate::{
    app::App,
    error::{Result, err},
    models::project::Project,
    repositories::transactional::projects,
};

/// The project named `project`, or a refusal when `user` does not see it.
pub fn find(app: &App, project: Option<&str>, user: i64) -> Result<Project> {
    let id = project
        .and_then(|id| Uuid::parse_str(id).ok())
        .filter(|id| !id.is_nil())
        .ok_or_else(|| err(400, "projectId is required"))?
        .to_string();
    let found = projects::seen_by(&*app.read()?, user, id)?;
    found.ok_or_else(|| err(403, "Access denied"))
}
