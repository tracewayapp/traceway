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
pub enum Tasks {
    /// Show one background task run by id with spans and linked errors
    ///
    /// This is the detail behind /tasks/<name>/<taskId>.
    ///
    /// --recorded-at is REQUIRED. The tasks table is daily-partitioned; the timestamp
    /// bounds the lookup to a window around it so ClickHouse prunes partitions instead
    /// of scanning all of them. Source it from the dashboard URL's t= param
    /// (/tasks/<name>/<id>?t=...) or a distributed-trace node's recordedAt.
    #[command(verbatim_doc_comment)]
    Show(Record),
}

#[derive(clap::Subcommand)]
pub enum AiTraces {
    /// Show one AI trace by id with its conversation
    ///
    /// The answer includes token/cost stats and the stored conversation. This is
    /// the detail behind /ai-traces/<name>/<id>. The UUID is the AI trace's own id,
    /// not the 32 hex traceId that "traces show" takes.
    ///
    /// --recorded-at is REQUIRED. The ai_traces table is daily-partitioned; the
    /// timestamp bounds the lookup to a window around it so ClickHouse prunes
    /// partitions instead of scanning all of them. Source it from the dashboard URL's
    /// t= param (/ai-traces/<name>/<id>?t=...) or a distributed-trace node's
    /// recordedAt.
    #[command(verbatim_doc_comment)]
    Show(Record),
}

#[derive(clap::Subcommand)]
pub enum Traces {
    /// Show the available service nodes for a trace id
    ///
    /// These make a cross-service timeline: endpoint, task, ai-trace, and exception
    /// nodes across the projects you can see. Time windows, retention and read limits
    /// can make the view incomplete. The GRAPH column reports partial or unavailable
    /// span graphs; exceptions on missing spans may be absent.
    ///
    /// The trace id is the traceId of an occurrence (in "exceptions show" /
    /// "exceptions occurrence" output) or of an endpoint, task or ai-trace: 32 hex
    /// characters, the OpenTelemetry trace id shared by all participating services.
    ///
    /// --recorded-at is REQUIRED. The lookup is bounded to a window around it so
    /// ClickHouse prunes partitions instead of scanning all of them. Use the recordedAt
    /// of the occurrence/node you got the trace id from.
    #[command(verbatim_doc_comment)]
    Show(Record),
}

#[derive(clap::Args)]
pub struct Record {
    /// Id of the record
    id: String,
    /// Timestamp of the record, RFC3339 (required; its recordedAt, or the t= param of its dashboard URL)
    #[arg(long)]
    recorded_at: Option<String>,
}

impl Record {
    pub fn show(&self, context: &Context, resource: &str) -> Result {
        let mut project = context.project()?;
        show(
            &mut project,
            resource,
            &self.id,
            self.recorded_at.as_deref(),
        )
    }

    /// For what can be in several projects.
    pub fn show_unscoped(&self, context: &Context, resource: &str) -> Result {
        let mut session = context.session()?;
        let body = json!({"recordedAt": recorded_time(self.recorded_at.as_deref())?});
        session.post(&format!("{resource}/{}", path_id(&self.id)?), &[], body)
    }
}

/// The records of a table are found by their time, as an index would.
fn recorded_time(text: Option<&str>) -> Result<&str> {
    let text = text.ok_or_else(|| usage("--recorded-at is required"))?;
    time::parse(text).map_err(|e| usage(format!("--recorded-at: {e}")))?;
    Ok(text)
}

/// An id that is safe to put in a path.
fn path_id(id: &str) -> Result<String> {
    if id.is_empty() || id.contains(['/', '?', '#', '%']) || matches!(id, "." | "..") {
        return Err(usage(format!("invalid id {id:?}")));
    }
    Ok(crate::api::segment(id))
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

// The flags of a command that lists records.
#[derive(clap::Args)]
pub struct Rows {
    #[command(flatten)]
    range: Range,
    #[command(flatten)]
    pagination: Pagination,
    /// Sort field
    #[arg(long)]
    order_by: Option<String>,
    /// Sort direction: asc or desc
    #[arg(long, default_value = "desc")]
    sort_direction: String,
    /// Match attribute values, such as a user id
    #[arg(long, default_value = "", hide_default_value = true)]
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
    /// List the sessions that started in a time window, newest first
    ///
    /// These are the project's user sessions (browser, Flutter, Android, iOS). Each row
    /// has the session id and startedAt that "sessions show" takes, its duration, the
    /// app version and whether a replay was recorded. --search matches the session id,
    /// the client IP and attribute values such as a user id or email.
    #[command(
        verbatim_doc_comment,
        mut_arg("order_by", |arg| arg.help("Sort field: startedAt or duration (default: startedAt)")),
        mut_arg("search", |arg| arg.help("Match the session id, client IP or an attribute value (user id, email, ...)")),
    )]
    List(Rows),
    /// Show one session by id with the exceptions that fired during it
    ///
    /// This is the detail behind /sessions/<sessionId>.
    ///
    /// --started-at bounds the lookup to a window around the session's start (sessions
    /// are partitioned on started_at, not recorded_at), so ClickHouse prunes partitions
    /// instead of scanning all of them. Pass it when you have it: the startedAt of
    /// "sessions list", the URL's from=, or the recordedAt of a linked exception
    /// occurrence (it falls inside the window). Without it the start is looked up
    /// first among the sessions of the last 30 days.
    #[command(verbatim_doc_comment)]
    Show {
        /// Session UUID, from "sessions list"
        id: String,
        /// Session start timestamp, RFC3339 (from sessions list, the session's startedAt or a linked occurrence's recordedAt; looked up when omitted)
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
                    None => session_start(&mut project, &id)?.ok_or_else(|| {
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
