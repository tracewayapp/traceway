//! The notifications a project sent.

use std::sync::Arc;

use axum::{Json, Router, extract::State, routing::post};
use chrono::{DateTime, Utc};
use serde::Deserialize;

use crate::{
    app::App,
    error::{Result, internal},
    middleware::{
        endpoint::{Role, allow},
        extract::Body,
    },
    models::{
        fired_notification::{FiredFilter, FiredNotification},
        page::{Page, Paginated},
        project::Project,
    },
    repositories::telemetry::fired_notifications,
};

pub fn routes() -> Router<Arc<App>> {
    Router::new().route(
        "/api/notification-history",
        post(allow(Role::Project, list).agents_read()),
    )
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct List {
    from_date: Option<DateTime<Utc>>,
    to_date: Option<DateTime<Utc>>,
    #[serde(default)]
    search: String,
    pagination: Page,
}

fn list(
    State(app): State<Arc<App>>,
    project: Project,
    Body(input): Body<List>,
) -> Result<Json<Paginated<FiredNotification>>> {
    let page = input.pagination.check()?;
    let filter = FiredFilter {
        from: input.from_date,
        to: input.to_date,
        search: input.search,
    };
    let (data, total) = fired_notifications::list(&*app.view(None)?, &project.id, &filter, page)?;
    Ok(Json(Paginated {
        data,
        pagination: page.of(usize::try_from(total).map_err(internal)?),
    }))
}
