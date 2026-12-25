//! What an account sees: its organizations, their projects, and its own preferences.

use std::sync::Arc;

use axum::Router;
use serde::Serialize;

use crate::{
    Connection,
    app::App,
    error::{Result, err},
    middleware::origin,
    models::{organization::Membership, project::Details, user::User},
    repositories::transactional::{organizations, projects, users},
};

pub fn routes() -> Router<Arc<App>> {
    Router::new()
        .merge(super::organizations::routes())
        .merge(super::preferences::routes())
        .merge(super::projects::routes())
        .merge(super::slow_endpoints::routes())
}

/// What the dashboard loads when somebody signs in.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Bundle {
    pub token: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub refresh_token: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub expires_in: Option<i64>,
    user: User,
    /// The project that was created along with the organization.
    #[serde(skip_serializing_if = "Option::is_none")]
    project: Option<Details>,
    pub projects: Vec<Details>,
    pub organizations: Vec<Membership>,
}

impl Bundle {
    /// Everything but a token.
    pub fn read(db: &Connection, user: i64, base: &str) -> Result<Self> {
        let account = users::find(db, user)?.ok_or_else(|| err(401, ""))?;
        let organizations = organizations::of_user(db, user)?;
        Ok(Self {
            token: String::new(),
            refresh_token: None,
            expires_in: None,
            user: account,
            project: None,
            projects: projects::list(db, user, &origin::instance(base))?,
            organizations,
        })
    }

    pub fn with_first_project(mut self) -> Self {
        self.project = self.projects.first().cloned();
        self
    }
}
