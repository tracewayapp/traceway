//! The endpoints and the tasks of a project, grouped by name.

mod legacy;
mod scope;
mod stats;

use std::sync::Arc;

use axum::{Json, Router, extract::State, routing::post};
use chrono::{DateTime, Utc};
use serde::Deserialize;
use serde_json::Value;

use crate::{
    account::Project,
    app::App,
    details::method,
    error::Result,
    http::{
        endpoint::{Role, allow},
        extract::Body,
        page::{Page as PageRequest, Paginated},
    },
    monitoring,
};
use stats::{Order, Sort, Stats};

pub use legacy::{Page, SEARCH};
pub use scope::{Kind, QUANTILES, Scope, contains, percentile, quantile, runs, tally};
pub use stats::{impacts, worst};

pub fn routes() -> Router<Arc<App>> {
    use Role::Project;
    Router::new()
        .route(
            "/api/endpoints/grouped",
            post(allow(Project, endpoints).agents_read()),
        )
        .route(
            "/api/tasks/grouped",
            post(allow(Project, tasks).agents_read()),
        )
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct List {
    /// The beginning, when it is left out.
    #[serde(default)]
    from_date: DateTime<Utc>,
    to_date: DateTime<Utc>,
    #[serde(default)]
    search: String,
    #[serde(default)]
    root_filter: String,
    #[serde(default)]
    method_filter: String,
    #[serde(default)]
    order_by: String,
    #[serde(default)]
    sort_direction: String,
    pagination: PageRequest,
}

fn endpoints(
    State(app): State<Arc<App>>,
    project: Project,
    Body(mut list): Body<List>,
) -> Result<Json<Paginated<Value>>> {
    list.method_filter = method(&list.method_filter)?;
    let _failing = monitoring::error_context("error loading stats");
    let _loading = monitoring::span("loading grouped endpoints");
    list.read(&app, &project.id, Kind::Endpoint)
}

fn tasks(
    State(app): State<Arc<App>>,
    project: Project,
    Body(mut list): Body<List>,
) -> Result<Json<Paginated<Value>>> {
    list.method_filter.clear();
    let _failing = monitoring::error_context("error loading stats by name");
    let _loading = monitoring::span("loading grouped tasks");
    list.read(&app, &project.id, Kind::Task)
}

impl List {
    fn read(self, app: &App, project: &str, kind: Kind) -> Result<Json<Paginated<Value>>> {
        let page = self.pagination.check()?;
        let mut scope = Scope::new(kind.table(), project, self.from_date, self.to_date);
        scope.filter(
            kind.column(),
            &self.search,
            &self.root_filter,
            &self.method_filter,
        );
        let sort = Sort {
            order: Order::named(&self.order_by, kind),
            ascending: self.sort_direction == "asc",
        };
        let (groups, count) = Stats::page(&*app.view(None)?, kind, &scope, sort, page)?;
        let groups = groups.into_iter().map(|group| group.into_json(kind));
        Ok(Json(Paginated {
            data: groups.collect::<Result<_>>()?,
            pagination: page.of(count),
        }))
    }
}
