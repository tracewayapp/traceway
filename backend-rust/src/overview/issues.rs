//! The issues of all projects of an organization, as if they were one project.

use std::{collections::BTreeMap, sync::Arc};

use axum::{
    Json,
    extract::{Path, State},
};
use chrono::{DateTime, Utc};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

use super::{check_range, incomplete, projects};
use crate::{
    app::App,
    date,
    error::{Result, validation},
    http::{
        extract::Body,
        page::{Page, Pagination},
    },
    issues, monitoring,
};

/// Issues that can be paged through: every project is asked for all of them up to the page.
const MAX_LISTED: usize = 1000;

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Search {
    #[serde(default)]
    from_date: DateTime<Utc>,
    to_date: DateTime<Utc>,
    #[serde(default)]
    order_by: String,
    #[serde(default)]
    search: String,
    #[serde(default)]
    search_type: String,
    pagination: Page,
}

#[derive(Serialize)]
pub(super) struct Issues {
    data: Vec<Value>,
    pagination: Pagination,
    /// Whether something of a project is missing.
    partial: bool,
}

pub(super) fn list(
    State(app): State<Arc<App>>,
    Path(organization): Path<i64>,
    Body(search): Body<Search>,
) -> Result<Json<Issues>> {
    let page = search.pagination.check()?;
    check_range(search.from_date, search.to_date)?;
    if page.offset() + page.size() > MAX_LISTED {
        let message = "Only the first 1000 issues can be paged; narrow the time range or search";
        return Err(validation(message));
    }
    let projects = projects(&*app.read()?, organization)?;
    let (order, ascending) = match search.order_by.strip_suffix("_asc") {
        Some(order) => (order, true),
        None => (search.order_by.as_str(), false),
    };
    let (field, order_by) = match order {
        "first_seen" => ("firstSeen", search.order_by.as_str()),
        "last_seen" => ("lastSeen", search.order_by.as_str()),
        "count" => ("count", search.order_by.as_str()),
        _ => ("lastSeen", "last_seen"),
    };
    let ascending = ascending && order_by == search.order_by;
    let request = json!({
        "fromDate": search.from_date,
        "toDate": search.to_date,
        "orderBy": order_by,
        "search": search.search,
        "searchType": search.search_type,
        "pagination": {"page": 1, "pageSize": page.offset() + page.size()},
    });
    let request = request.to_string();

    let mut partial = false;
    let mut total = 0;
    let mut data = Vec::new();
    for (project, name) in projects {
        let span = format!("org overview issues: project {project}");
        let listed = monitoring::spanned(&span, &[], || {
            issues::list(
                &app,
                "exception-stack-traces",
                request.as_bytes(),
                &project,
                true,
            )
        });
        let mut listed = match listed {
            Ok(listed) => listed,
            Err(e) if e.status() < 500 => return Err(e),
            Err(e) => {
                incomplete(&format!("load issues for project {project}"), &e);
                partial = true;
                continue;
            }
        };
        total += listed["pagination"]["total"].as_u64().unwrap_or_default() as usize;
        let issues = listed["data"].as_array_mut().map(std::mem::take);
        data.extend(issues.into_iter().flatten().map(|mut issue| {
            issue["projectId"] = json!(project);
            issue["projectName"] = json!(name);
            issue
        }));
    }
    data.sort_by_cached_key(|issue| {
        let seen = || date(text(issue, field)).map_or(0, |at| at.timestamp_micros());
        let rank = issue[field].as_i64().unwrap_or_else(seen);
        let rank = if ascending { rank } else { -rank };
        let tie = ["exceptionHash", "projectId"].map(|key| text(issue, key).to_owned());
        (rank, tie)
    });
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

fn text<'a>(issue: &'a Value, key: &str) -> &'a str {
    issue[key].as_str().unwrap_or_default()
}

/// Adds how often each issue was seen in each hour of the last day. False when some could not be read.
fn add_trends(app: &App, issues: &mut [Value]) -> bool {
    let mut complete = true;
    let mut projects = BTreeMap::<String, Vec<&mut Value>>::new();
    for issue in issues {
        let project = text(issue, "projectId").to_owned();
        projects.entry(project).or_default().push(issue);
    }
    for (project, issues) in projects {
        let hashes: Vec<_> = issues.iter().map(|i| text(i, "exceptionHash")).collect();
        let span = format!("org overview issue trends: project {project}");
        let read = monitoring::spanned(&span, &[], || {
            issues::hourly(&*app.view(None)?, &project, &hashes)
        });
        match read {
            Ok(trends) => {
                for issue in issues {
                    if let Some(trend) = trends.get(text(issue, "exceptionHash")) {
                        issue["hourlyTrend"] = json!(trend);
                    }
                }
            }
            Err(e) => {
                incomplete(&format!("load issue trends for project {project}"), &e);
                complete = false;
            }
        }
    }
    complete
}
