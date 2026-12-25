//! Remote configuration of the browser and app SDKs: rules and captures decide what each client
//! records and uploads, and clients poll for the outcome over OpAMP.

mod captures;
mod conditions;
mod evaluate;
mod matcher;
pub mod progress;
pub mod reasons;
mod rules;
mod settings;
mod wire;

use std::{env, sync::Arc};

use axum::{
    Router,
    routing::{delete, get, post, put},
};
use rusqlite::params;

pub use conditions::compare_versions;

use crate::{
    Connection,
    app::App,
    controllers::account::Project,
    error::{Result, err},
    middleware::endpoint::{Role, allow},
};

pub fn routes() -> Router<Arc<App>> {
    use Role::{Project, ProjectWriter};
    Router::new()
        .route(
            "/api/sdk-config/rules",
            get(allow(Project, rules::list).agents_read())
                .post(allow(ProjectWriter, rules::create).agents_write()),
        )
        .route(
            "/api/sdk-config/rules/reorder",
            put(allow(ProjectWriter, rules::reorder).agents_write()),
        )
        .route(
            "/api/sdk-config/rules/{id}",
            put(allow(ProjectWriter, rules::update).agents_write())
                .delete(allow(ProjectWriter, rules::delete).agents_write()),
        )
        .route(
            "/api/sdk-config/preview",
            post(allow(Project, evaluate::preview).agents_read()),
        )
        .route(
            "/api/sdk-config/captures",
            get(allow(Project, captures::list)).post(allow(ProjectWriter, captures::create)),
        )
        .route(
            "/api/sdk-config/captures/{id}",
            delete(allow(ProjectWriter, captures::cancel)),
        )
        .merge(wire::routes())
}

/// How often clients poll, in seconds.
fn heartbeat() -> u64 {
    env::var("OPAMP_POLL_INTERVAL_SECONDS")
        .ok()
        .and_then(|seconds| seconds.parse::<i64>().ok())
        .unwrap_or(300)
        .clamp(60, 86400) as u64
}

/// The projects instrumented by a browser or app SDK.
pub fn is_client(framework: &str) -> bool {
    matches!(
        framework,
        "react" | "svelte" | "vuejs" | "jquery" | "react-native" | "flutter" | "android" | "ios"
    )
}

/// Refuses a project whose SDK does not poll for its configuration.
fn check(db: &Connection, project: &str) -> Result<()> {
    let framework: String = db.query_row(
        "SELECT framework FROM projects WHERE id=?",
        [project],
        |row| row.get(0),
    )?;
    if !is_client(&framework) {
        return Err(err(
            403,
            "Remote SDK configuration is only available for browser, Flutter, iOS, Android and React Native projects",
        ));
    }
    Ok(())
}

/// Makes changes to the rules or captures of a project take turns, so that its limits hold.
fn lock(db: &Connection, project: &Project) -> Result<()> {
    db.execute(
        "UPDATE projects SET name=name WHERE id=?",
        params![project.id],
    )?;
    Ok(())
}
