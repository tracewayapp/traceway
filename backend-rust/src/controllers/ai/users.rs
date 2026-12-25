//! What each user's conversations add up to.

use std::sync::Arc;

use axum::{Json, extract::State};

use crate::{
    app::App,
    error::Result,
    middleware::extract::Body,
    models::{
        ai_trace::{Search, User},
        page::Paginated,
        project::Project,
    },
    monitoring,
    repositories::telemetry::ai_users,
};

pub(super) fn grouped(
    State(app): State<Arc<App>>,
    project: Project,
    Body(search): Body<Search>,
) -> Result<Json<Paginated<User>>> {
    let page = search.pagination.check()?;
    let _loading = monitoring::span("loading ai user stats");
    let (data, count) = ai_users::list(&*app.view(None)?, &project.id, &search)?;
    Ok(Json(Paginated {
        data,
        pagination: page.of(count),
    }))
}
