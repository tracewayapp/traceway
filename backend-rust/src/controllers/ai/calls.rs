//! The calls themselves: grouped by the name of their trace, those of one name, and one of them.

use std::sync::Arc;

use axum::{
    Json,
    extract::{Path, State},
};
use chrono::{DateTime, Utc};
use serde::{Deserialize, Serialize};
use uuid::Uuid;

use super::{Payload, payload};
use crate::{
    app::App,
    error::{Result, err},
    middleware::extract::{Body, Query, Raw},
    models::{
        ai_trace::{Call, CallStats, Group, Search},
        page::{Paginated, Pagination},
        project::Project,
        span::{Span, Status},
    },
    monitoring,
    repositories::telemetry::{ai_traces, span_graph::Graphs},
};

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct GroupedSearch {
    #[serde(flatten)]
    base: Search,
    #[serde(default)]
    root_filter: String,
}

pub(super) fn grouped(
    State(app): State<Arc<App>>,
    project: Project,
    Body(GroupedSearch { base, root_filter }): Body<GroupedSearch>,
) -> Result<Json<Paginated<Group>>> {
    let page = base.pagination.check()?;
    let _loading = monitoring::span("loading ai trace stats");
    let db = app.view(None)?;
    let (data, count) = ai_traces::groups(&db, &project.id, &base, &root_filter)?;
    Ok(Json(Paginated {
        data,
        pagination: page.of(count),
    }))
}

#[derive(Serialize)]
pub(super) struct Calls {
    data: Vec<Call>,
    pagination: Pagination,
    stats: CallStats,
}

pub(super) fn list(
    State(app): State<Arc<App>>,
    project: Project,
    query: Query,
    Body(search): Body<Search>,
) -> Result<Json<Calls>> {
    let name = query.text("traceName");
    if name.is_empty() {
        return Err(err(400, "traceName is required"));
    }
    let page = search.pagination.check()?;
    let _loading = monitoring::span("loading ai traces");
    let (data, count, stats) = ai_traces::list(&*app.view(None)?, &project.id, name, &search)?;
    Ok(Json(Calls {
        data,
        pagination: page.of(count),
        stats,
    }))
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Detail {
    ai_trace: Call,
    span_graph_status: Status,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    spans: Vec<Span>,
    #[serde(skip_serializing_if = "Option::is_none")]
    conversation: Option<Payload>,
}

/// When the call was made, roughly, which makes it quicker to find.
#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Hint {
    recorded_at: Option<DateTime<Utc>>,
}

pub(super) fn read(
    State(app): State<Arc<App>>,
    project: Project,
    Path(id): Path<Uuid>,
    Raw(body): Raw,
) -> Result<Json<Detail>> {
    let hint: Hint = serde_json::from_slice(&body).unwrap_or_default();
    let db = app.view(None)?;
    let call = ai_traces::find(&db, &project.id, id, hint.recorded_at)?
        .ok_or_else(|| err(404, "AI trace not found"))?;
    let graph = Graphs::new(&db).read(
        &call.project_id,
        &call.trace_id,
        &call.span_id,
        call.recorded_at,
    )?;
    drop(db);
    Ok(Json(Detail {
        conversation: payload(&call),
        ai_trace: call,
        span_graph_status: graph.status,
        spans: graph.spans,
    }))
}
