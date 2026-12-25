//! The issues of all projects of an organization, as if they were one project.

use std::{cmp::Reverse, collections::BTreeMap, sync::Arc};

use axum::{
    Json,
    extract::{Path, State},
};
use serde::Serialize;

use super::{check_range, incomplete, projects};
use crate::{
    app::App,
    controllers::issues::{self, Group, List},
    error::{Result, validation},
    middleware::extract::Body,
    models::page::Pagination,
    monitoring,
    time::date,
};

/// Issues that can be paged through: every project is asked for all of them up to the page.
const MAX_LISTED: usize = 1000;

/// An issue and the project it is of.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Issue {
    #[serde(flatten)]
    group: Group,
    project_id: String,
    project_name: String,
}

#[derive(Serialize)]
pub(super) struct Issues {
    data: Vec<Issue>,
    pagination: Pagination,
    /// Whether something of a project is missing.
    partial: bool,
}

pub(super) fn list(
    State(app): State<Arc<App>>,
    Path(organization): Path<i64>,
    Body(mut list): Body<List>,
) -> Result<Json<Issues>> {
    let page = list.pagination.check()?;
    check_range(list.from_date, list.to_date)?;
    let end = page.offset() + page.size();
    if end > MAX_LISTED {
        let message = "Only the first 1000 issues can be paged; narrow the time range or search";
        return Err(validation(message));
    }
    let projects = projects(&*app.read()?, organization)?;
    let order = list.order_by.trim_end_matches("_asc");
    if !["first_seen", "last_seen", "count"].contains(&order) {
        list.order_by = "last_seen".into();
    }
    let (order, ascending) = match list.order_by.strip_suffix("_asc") {
        Some(order) => (order, true),
        None => (list.order_by.as_str(), false),
    };

    let mut partial = false;
    let mut total = 0;
    let mut data = Vec::new();
    for (project, name) in projects {
        let span = format!("org overview issues: project {project}");
        let read = monitoring::spanned(&span, &[], || {
            list.read(&*app.view(None)?, &project, end, 0)
        });
        match read {
            Ok((groups, count)) => {
                total += count;
                data.extend(groups.into_iter().map(|group| Issue {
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
        |Issue {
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
fn add_trends(app: &App, issues: &mut [Issue]) -> bool {
    let mut complete = true;
    let mut projects = BTreeMap::<String, Vec<&mut Group>>::new();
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
