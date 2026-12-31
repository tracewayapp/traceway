//! What there is to look at: the profiled services, and the types, servers and labels of one.

use std::{
    collections::BTreeMap,
    sync::Arc,
    time::{Duration, Instant},
};

use axum::{Json, extract::State};
use chrono::{DateTime, TimeDelta, Utc};
use serde::Deserialize;

use crate::{
    app::App,
    error::{Result, err},
    middleware::extract::Body,
    models::{
        page::{Page, Paginated},
        profile::{Dimensions, Group, Selection, Type},
        project::Project,
    },
    profiling::project,
    repositories::telemetry::profiles,
};

/// How far back a type still counts.
const TYPES_KEPT: TimeDelta = TimeDelta::days(30);
/// How long is spent on finding the values of labels.
const LABELS_WITHIN: Duration = Duration::from_secs(10);

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Search {
    #[serde(default)]
    from_date: DateTime<Utc>,
    to_date: DateTime<Utc>,
    pagination: Page,
    #[serde(default)]
    order_by: String,
    #[serde(default)]
    sort_direction: String,
    #[serde(default)]
    search: String,
}

pub(super) fn grouped(
    State(app): State<Arc<App>>,
    project: Project,
    Body(search): Body<Search>,
) -> Result<Json<Paginated<Group>>> {
    let page = search.pagination.check()?;
    let range = (search.from_date, search.to_date);
    let mut groups = profiles::grouped(&*app.view(None)?, &project.id, range, &search.search)?;
    groups.sort_by(|a, b| {
        let order = match search.order_by.as_str() {
            "sample_count" => a.sample_count.cmp(&b.sample_count),
            "profile_count" => a.profile_count.cmp(&b.profile_count),
            "last_seen" => a.last_seen.cmp(&b.last_seen),
            _ => a.total_value.cmp(&b.total_value),
        };
        if search.sort_direction == "asc" {
            order
        } else {
            order.reverse()
        }
    });
    let pagination = page.of(groups.len());
    let data = groups.into_iter().skip(page.offset()).take(page.size());
    Ok(Json(Paginated {
        data: data.collect(),
        pagination,
    }))
}

/// The values of each label, for the service and type that are asked for.
pub(super) fn labels(
    State(app): State<Arc<App>>,
    owner: Project,
    Body(selection): Body<Selection>,
) -> Result<Json<BTreeMap<String, Vec<String>>>> {
    selection.check()?;
    let (_, allowed) = project(&app, &owner.id)?;
    let db = app.view(Some(Instant::now() + LABELS_WITHIN))?;
    let found = profiles::labels(&db, &owner.id, &selection, &allowed)?;
    Ok(Json(found))
}

pub(super) fn dimensions(
    State(app): State<Arc<App>>,
    project: Project,
    Body(selection): Body<Selection>,
) -> Result<Json<Dimensions>> {
    selection.check()?;
    let found = profiles::dimensions(&*app.view(None)?, &project.id, &selection)?;
    Ok(Json(found))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Service {
    #[serde(default)]
    from_date: DateTime<Utc>,
    to_date: DateTime<Utc>,
    #[serde(default)]
    service_name: String,
}

/// The types of profile a service sent.
pub(super) fn types(
    State(app): State<Arc<App>>,
    project: Project,
    Body(service): Body<Service>,
) -> Result<Json<Vec<Type>>> {
    if service.service_name.is_empty() {
        return Err(err(400, "serviceName is required"));
    }
    // A type stays listed while nothing of it came in the chosen range.
    let from = service.from_date.min(service.to_date - TYPES_KEPT);
    let range = (from, service.to_date);
    let types = profiles::types(&*app.view(None)?, &project.id, &service.service_name, range)?;
    Ok(Json(types))
}
