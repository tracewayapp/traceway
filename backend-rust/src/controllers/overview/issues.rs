//! The issues of all projects of an organization, as if they were one project.

use std::{cmp::Reverse, collections::BTreeMap, sync::Arc};

use axum::{
    Json,
    extract::{Path, State},
};
use serde::Serialize;

use super::{check_range, incomplete};
use crate::{
    app::App,
    error::{Result, validation},
    middleware::extract::Body,
    models::{
        issue::{Issue, IssueFilter},
        page::Pagination,
    },
    monitoring,
    repositories::{telemetry::issues, transactional::projects},
    time::date,
};

/// Issues that can be paged through: every project is asked for all of them up to the page.
const MAX_LISTED: usize = 1000;

/// An issue and the project it is of.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Listed {
    #[serde(flatten)]
    group: Issue,
    project_id: String,
    project_name: String,
}

#[derive(Serialize)]
pub(super) struct Issues {
    data: Vec<Listed>,
    pagination: Pagination,
    /// Whether something of a project is missing.
    partial: bool,
}

pub(super) fn list(
    State(app): State<Arc<App>>,
    Path(organization): Path<i64>,
    Body(mut filter): Body<IssueFilter>,
) -> Result<Json<Issues>> {
    let page = filter.pagination.check()?;
    check_range(filter.from_date, filter.to_date)?;
    let end = page.offset() + page.size();
    if end > MAX_LISTED {
        let message = "Only the first 1000 issues can be paged; narrow the time range or search";
        return Err(validation(message));
    }
    let projects = projects::names(&*app.read()?, organization)?;
    let order = filter.order_by.trim_end_matches("_asc");
    if !["first_seen", "last_seen", "count"].contains(&order) {
        filter.order_by = "last_seen".into();
    }
    let (order, ascending) = match filter.order_by.strip_suffix("_asc") {
        Some(order) => (order, true),
        None => (filter.order_by.as_str(), false),
    };

    let mut partial = false;
    let mut total = 0;
    let mut data = Vec::new();
    for (project, name) in projects {
        let span = format!("org overview issues: project {project}");
        let read = monitoring::spanned(&span, &[], || {
            issues::list(&*app.view(None)?, &project, &filter, end, 0)
        });
        match read {
            Ok((groups, count)) => {
                total += count;
                data.extend(groups.into_iter().map(|group| Listed {
                    group,
                    project_id: project.clone(),
                    project_name: name.clone(),
                }));
            }
            Err(e) => {
                incomplete(&format!("load issues for project {project}"), &e);
                partial = true;
            }
        }
    }
    data.sort_by_cached_key(
        |Listed {
             group, project_id, ..
         }| {
            let seen = |at: &str| date(at).map_or(0, |at| at.timestamp_micros());
            let rank = match order {
                "count" => group.count as i64,
                "first_seen" => seen(&group.first_seen),
                _ => seen(&group.last_seen),
            };
            let rank = if ascending {
                Reverse(-rank)
            } else {
                Reverse(rank)
            };
            (rank, group.exception_hash.clone(), project_id.clone())
        },
    );
    let data = data.into_iter().skip(page.offset()).take(page.size());
    let mut data: Vec<_> = data.collect();
    partial |= !add_trends(&app, &mut data);

    // The last page that can be asked for is the last one there is.
    let reachable = MAX_LISTED / page.size() * page.size();
    let mut pagination = page.of(total);
    pagination.total_pages = pagination.total_pages.min(page.of(reachable).total_pages);
    Ok(Json(Issues {
        data,
        pagination,
        partial,
    }))
}

/// Adds how often each issue was seen in each hour of the last day. False when some could not be read.
fn add_trends(app: &App, issues: &mut [Listed]) -> bool {
    let mut complete = true;
    let mut projects = BTreeMap::<String, Vec<&mut Issue>>::new();
    for issue in issues {
        let groups = projects.entry(issue.project_id.clone()).or_default();
        groups.push(&mut issue.group);
    }
    for (project, groups) in projects {
        let span = format!("org overview issue trends: project {project}");
        let read = monitoring::spanned(&span, &[], || {
            issues::add_trends(&*app.view(None)?, &project, groups)
        });
        if let Err(e) = read {
            incomplete(&format!("load issue trends for project {project}"), &e);
            complete = false;
        }
    }
    complete
}
