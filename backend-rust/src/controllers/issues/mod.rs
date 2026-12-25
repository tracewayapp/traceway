//! Issues: the exceptions and messages of a project, grouped by what they have in common.

mod archive;

use std::sync::Arc;

use axum::{
    Json, Router,
    extract::{Path, State},
    routing::post,
};
use serde::{Deserialize, Serialize};
use uuid::Uuid;

use crate::{
    app::App,
    controllers::details::recorded_at,
    error::{Result, err},
    middleware::{
        endpoint::{Role, allow},
        extract::{Body, Raw, json},
    },
    models::{
        issue::{Issue, IssueFilter, Occurrence, Owner},
        page::{Page, Paginated, Pagination},
        project::Project,
        session_recording::Playback,
    },
    monitoring,
    repositories::telemetry::issues,
    services::{issue_owner, recordings},
    time::stamp,
};

pub fn routes() -> Router<Arc<App>> {
    use Role::{Project, ProjectWriter};
    Router::new()
        .route(
            "/api/exception-stack-traces",
            post(allow(Project, groups).agents_read()),
        )
        .route(
            "/api/exception-stack-traces/archive",
            post(allow(ProjectWriter, archive::archive).agents_write()),
        )
        .route(
            "/api/exception-stack-traces/unarchive",
            post(allow(ProjectWriter, archive::unarchive).agents_write()),
        )
        .route(
            "/api/exception-stack-traces/by-id/{exceptionId}",
            post(allow(Project, occurrence).agents_read()),
        )
        .route(
            "/api/exception-stack-traces/{hash}",
            post(allow(Project, group).agents_read()),
        )
}

#[derive(Serialize)]
struct GroupDetail {
    group: Issue,
    pagination: Pagination,
    /// Of the newest occurrence on the page.
    #[serde(flatten)]
    context: Context,
    occurrences: Vec<Occurrence>,
}

#[derive(Serialize)]
struct OccurrenceDetail {
    exception: Occurrence,
    #[serde(flatten)]
    context: Context,
}

/// What surrounded an occurrence.
#[derive(Default, Serialize)]
#[serde(rename_all = "camelCase")]
struct Context {
    #[serde(skip_serializing_if = "Option::is_none")]
    session_id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    related_entity: Option<Owner>,
    #[serde(skip_serializing_if = "Option::is_none")]
    session_recording: Option<Playback>,
}

fn groups(
    State(app): State<Arc<App>>,
    project: Project,
    Body(filter): Body<IssueFilter>,
) -> Result<Json<Paginated<Issue>>> {
    let page = filter.pagination.check()?;
    let db = app.view(None)?;
    let (mut groups, total) = {
        let _loading = monitoring::span("loading grouped exceptions");
        issues::list(&db, &project.id, &filter, page.size(), page.offset())?
    };
    if !groups.is_empty() {
        let _loading = monitoring::span("loading hourly trends");
        issues::add_trends(&db, &project.id, groups.iter_mut().collect())?;
    }
    Ok(Json(Paginated {
        data: groups,
        pagination: page.of(total),
    }))
}

fn group(
    State(app): State<Arc<App>>,
    project: Project,
    Path(hash): Path<String>,
    Raw(body): Raw,
) -> Result<Json<GroupDetail>> {
    #[derive(Deserialize)]
    struct Request {
        pagination: Page,
    }
    // The dashboard links to an issue without saying which page of it.
    let page = json::<Request>(&body)
        .and_then(|request| request.pagination.check())
        .unwrap_or(Page::new(1, 20));
    let (group, occurrences) = {
        let db = app.view(None)?;
        let _loading = monitoring::span("loading exception by hash");
        let group = issues::find(&db, &project.id, &hash)?
            .ok_or_else(|| err(404, "Exception not found"))?;
        let occurrences = issues::occurrences(&db, &project.id, &hash, page)?;
        (group, occurrences)
    };
    let newest = occurrences.first();
    Ok(Json(GroupDetail {
        context: newest
            .map(|newest| Context::of(&app, newest))
            .unwrap_or_default(),
        pagination: page.of(group.count),
        group,
        occurrences,
    }))
}

fn occurrence(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<Uuid>,
    Raw(body): Raw,
) -> Result<Json<OccurrenceDetail>> {
    // A client's id may repeat; the time says which of them is meant.
    let at = recorded_at(&body).map(stamp);
    let exception = {
        let db = app.view(None)?;
        let _loading = monitoring::span("loading exception by id");
        issues::occurrence(&db, &project.id, &id.to_string(), at.as_deref())?
            .ok_or_else(|| err(404, "Exception not found"))?
    };
    Ok(Json(OccurrenceDetail {
        context: Context::of(&app, &exception),
        exception,
    }))
}

impl Context {
    /// An occurrence is worth showing without the rest, so what fails to load is left out.
    fn of(app: &App, item: &Occurrence) -> Self {
        let related_entity = issue_owner::find(
            app,
            &item.project_id,
            &item.trace_id,
            &item.span_id,
            &item.recorded_at,
        );
        Self {
            session_id: item.session_id.clone(),
            related_entity: related_entity.unwrap_or_else(|error| {
                monitoring::capture_error(
                    &format!("failed to find the related entity of exception {}", item.id),
                    &error,
                );
                None
            }),
            session_recording: recordings::clip(app, &item.project_id, &item.id).unwrap_or_else(
                |error| {
                    monitoring::capture_error(
                        &format!("failed to load the recording of exception {}", item.id),
                        &error,
                    );
                    None
                },
            ),
        }
    }
}
