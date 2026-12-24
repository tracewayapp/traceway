//! What an app recorded: runs of endpoints and tasks, AI calls, traces and sessions.
use super::{Context, Project};
use crate::{
    api::Api,
    args::{Pagination, one_of},
    error::{Failure, Kind, Result, usage},
    time::{self, Range, stamp},
};
use chrono::{TimeDelta, Utc};
use serde_json::{Value, json};

#[derive(clap::Subcommand)]
pub enum Show {
    Show {
        id: String,
        #[arg(long)]
        recorded_at: Option<String>,
    },
}

impl Show {
    pub fn run(&self, context: &Context, resource: &str) -> Result {
        let Self::Show { id, recorded_at } = self;
        show(
            &mut context.project()?,
            resource,
            id,
            recorded_at.as_deref(),
        )
    }

    /// For what can be in several projects.
    pub fn run_unscoped(&self, context: &Context, resource: &str) -> Result {
        let Self::Show { id, recorded_at } = self;
        let mut session = context.session()?;
        let body = json!({"recordedAt": recorded_time(recorded_at.as_deref())?});
        session.post(&format!("{resource}/{}", path_id(id)?), &[], body)
    }
}

/// The records of a table are found by their time, as an index would.
fn recorded_time(text: Option<&str>) -> Result<&str> {
    let text = text.ok_or_else(|| usage("--recorded-at is required"))?;
    time::parse(text).map_err(|e| usage(format!("--recorded-at: {e}")))?;
    Ok(text)
}

/// An id that is safe to put in a path.
fn path_id(id: &str) -> Result<&str> {
    if id.is_empty() || id.contains(['/', '?', '#']) || matches!(id, "." | "..") {
        return Err(usage(format!("invalid id {id:?}")));
    }
    Ok(id)
}

pub fn show<A: Api>(
    project: &mut Project<A>,
    resource: &str,
    id: &str,
    recorded_at: Option<&str>,
) -> Result {
    let body = json!({"recordedAt": recorded_time(recorded_at)?});
    project.post(&format!("{resource}/{}", path_id(id)?), body)
}

/// The requests to an endpoint.
pub fn requests<A: Api>(project: &mut Project<A>, endpoint: &str, body: Value) -> Result {
    use crate::api::{Body, Method};
    let query = [("endpoint", endpoint)];
    project.send(Method::POST, "endpoints/endpoint", &query, Body::Json(body))
}

/// The flags of a command that lists records.
#[derive(clap::Args)]
pub struct Rows {
    #[command(flatten)]
    range: Range,
    #[command(flatten)]
    pagination: Pagination,
    #[arg(long)]
    order_by: Option<String>,
    #[arg(long, default_value = "desc")]
    sort_direction: String,
    #[arg(long, default_value = "")]
    search: String,
}

impl Rows {
    pub fn body(&self, default_order: &str, orders: &[&str]) -> Result {
        let order_by = self.order_by.as_deref().unwrap_or(default_order);
        one_of("--order-by", order_by, orders)?;
        one_of("--sort-direction", &self.sort_direction, &["asc", "desc"])?;
        let (from, to) = self.range.resolve()?;
        Ok(json!({
            "fromDate": stamp(from),
            "toDate": stamp(to),
            "orderBy": order_by,
            "sortDirection": self.sort_direction,
            "search": self.search,
            "pagination": self.pagination.body()?,
        }))
    }
}

#[derive(clap::Subcommand)]
pub enum Sessions {
    List(Rows),
    Show {
        id: String,
        #[arg(long)]
        started_at: Option<String>,
    },
}

impl Sessions {
    pub fn run(&self, context: &Context) -> Result {
        let mut project = context.project()?;
        match self {
            Self::List(rows) => project.post(
                "sessions",
                rows.body("startedAt", &["startedAt", "duration"])?,
            ),
            Self::Show { id, started_at } => {
                let id = path_id(id)?;
                let start = match started_at {
                    Some(text) => {
                        time::parse(text).map_err(|e| usage(format!("--started-at: {e}")))?;
                        json!(text)
                    }
                    None => session_start(&mut project, id)?.ok_or_else(|| {
                        let message = "no session with this id started in the last 30 days";
                        Failure::new(Kind::NotFound, message).hint(format!(
                            "pass --started-at for an older session, or check the project ({} sessions list --since 7d)",
                            context.edition.binary()
                        ))
                    })?,
                };
                project.post(&format!("sessions/{id}"), json!({"startedAt": start}))
            }
        }
    }
}

/// Looks up when a session started, among those of the last 30 days.
pub fn session_start<A: Api>(project: &mut Project<A>, id: &str) -> Result<Option<Value>> {
    // The search compares text, and ids are stored in lower case with dashes.
    let id = uuid::Uuid::parse_str(id).map_or_else(|_| id.to_owned(), |id| id.to_string());
    let now = Utc::now();
    let body = json!({
        "fromDate": stamp(now - TimeDelta::days(30)),
        "toDate": stamp(now),
        "pagination": {"page": 1, "pageSize": 10},
        "search": id,
    });
    let mut page = project.post("sessions", body)?;
    let found = page["data"]
        .as_array_mut()
        .into_iter()
        .flatten()
        .find(|row| {
            let found = row["id"].as_str().unwrap_or_default();
            found.eq_ignore_ascii_case(&id)
        });
    Ok(found.map(|row| row["startedAt"].take()))
}
