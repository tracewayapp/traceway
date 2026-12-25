use super::{
    Context,
    records::{self, Rows},
};
use crate::{
    answers,
    args::{Pagination, one_of},
    error::{Result, usage},
    time::{Range, stamp},
};
use serde_json::json;

#[derive(clap::Subcommand)]
pub enum Command {
    /// Show one request (transaction) by id with spans and linked errors
    ///
    /// This is the per-request detail behind /endpoints/<name>/<endpointId>. For grouped
    /// p50/p95/p99 stats by route, use "endpoints list --search <name>" instead.
    ///
    /// --recorded-at is REQUIRED. The endpoints table is daily-partitioned; the
    /// timestamp bounds the lookup to a window around it so ClickHouse prunes
    /// partitions instead of scanning all of them. Take the id and recordedAt
    /// together from "endpoints requests <endpoint>", the dashboard URL's t= param
    /// (/endpoints/<name>/<id>?t=...) or a distributed-trace node's recordedAt.
    #[command(verbatim_doc_comment)]
    Show {
        /// Request UUID, from "endpoints requests"
        id: String,
        /// Transaction timestamp, RFC3339 (required; from the URL t= param)
        #[arg(long)]
        recorded_at: Option<String>,
    },
    /// List one endpoint's requests, slowest first, with the id and recordedAt endpoints show takes
    #[command(mut_arg("order_by", |arg| {
        arg.help("Sort field: duration, recordedAt or statusCode (default: duration)")
    }))]
    Requests {
        /// Full route name, e.g. "GET /api/users/:id"
        endpoint: String,
        #[command(flatten)]
        rows: Rows,
    },
    /// Endpoint latency bucketed over time (find when latency changed)
    ///
    /// This is the curve behind /endpoints in the dashboard. The server returns the
    /// top 5 endpoints ranked by --metric-type plus an "Other" bucket, each bucketed
    /// by --interval-minutes, so you can read down the buckets to find when a latency
    /// jump started. Each timestamp is the start of its bucket: the jump happened
    /// inside the first bucket that shows it. Re-run that bucket with --from/--to and
    /// a finer --interval-minutes to date it closely.
    ///
    /// This always returns the top endpoints by the chosen metric; it does not filter
    /// to one route. To track a specific endpoint that is not in the top 5, bisect
    /// "endpoints list --search <name>" over narrowing --from/--to windows instead.
    ///
    /// Values are in milliseconds. Use --output json for the full per-bucket series.
    #[command(verbatim_doc_comment)]
    Chart {
        #[command(flatten)]
        range: Range,
        /// Metric to chart: total_time, p50, p95, p99
        #[arg(long, default_value = "p95")]
        metric_type: String,
        /// Time bucket size in minutes (0 = server default of 5)
        #[arg(long, default_value_t = 0)]
        interval_minutes: i64,
    },
    /// Show the user-configured slow allowance for one endpoint
    ///
    /// Reports whether an endpoint has been marked slow by an operator, and by how
    /// much. The allowance (offsetMs) is added to the apdex and impact thresholds for
    /// that endpoint server-side, so latency up to the offset is an accepted baseline
    /// rather than a regression. The reason is the operator's note.
    ///
    /// An endpoint that was never marked slow returns offsetMs 0 and an empty reason.
    /// The offset shifts apdex/impact only; the raw p50/p95/p99 from "endpoints list"
    /// and "endpoints chart" are NOT adjusted by it. Pass the full route name, e.g.
    /// "GET /api/users/:id".
    #[command(verbatim_doc_comment)]
    Slow {
        /// Full route name, e.g. "GET /api/users/:id"
        endpoint: String,
    },
    /// List endpoints with p50/p95/p99 latency stats
    List {
        #[command(flatten)]
        range: Range,
        #[command(flatten)]
        pagination: Pagination,
        /// Free-text search filter for endpoint names
        #[arg(long, default_value = "", hide_default_value = true)]
        search: String,
        /// Sort field (impact, count, p95, lastSeen)
        #[arg(long, default_value = "impact")]
        order_by: String,
        /// Sort direction: asc or desc
        #[arg(long, default_value = "desc")]
        sort_direction: String,
    },
    /// Mark an endpoint as expected-slow (--offset-ms 0 removes the mark)
    MarkSlow {
        /// Full route name, e.g. "GET /api/users/:id"
        endpoint: String,
        /// Accepted extra latency in milliseconds; 0 removes the mark (required)
        #[arg(long)]
        offset_ms: u32,
        /// Why this latency is acceptable
        #[arg(long, default_value = "", hide_default_value = true)]
        reason: String,
    },
}

impl Command {
    pub fn run(&self, context: &Context) -> Result {
        let mut project = context.project()?;
        match self {
            Self::Show { id, recorded_at } => {
                records::show(&mut project, "endpoints", id, recorded_at.as_deref())
            }
            Self::Requests { endpoint, rows } => {
                let body = rows.body("duration", &["duration", "recordedAt", "statusCode"])?;
                records::requests(&mut project, endpoint, body)
            }
            Self::Chart {
                range,
                metric_type,
                interval_minutes,
            } => {
                one_of(
                    "--metric-type",
                    metric_type,
                    &["total_time", "p50", "p95", "p99"],
                )?;
                if *interval_minutes < 0 {
                    return Err(usage("--interval-minutes must be 0 or greater"));
                }
                let (from, to) = range.resolve()?;
                let body = json!({
                    "fromDate": stamp(from),
                    "toDate": stamp(to),
                    "metricType": metric_type,
                    "intervalMinutes": interval_minutes,
                });
                project.post("endpoints/chart", body)
            }
            Self::Slow { endpoint } => project.get("endpoints/slow", &[("endpoint", endpoint)]),
            Self::List {
                range,
                pagination,
                search,
                order_by,
                sort_direction,
            } => {
                one_of(
                    "--order-by",
                    order_by,
                    &["impact", "count", "lastSeen", "p95"],
                )?;
                one_of("--sort-direction", sort_direction, &["asc", "desc"])?;
                let pagination = pagination.body()?;
                let (from, to) = range.resolve()?;
                let body = json!({
                    "fromDate": stamp(from),
                    "toDate": stamp(to),
                    "orderBy": order_by,
                    "search": search,
                    "sortDirection": sort_direction,
                    "pagination": pagination,
                });
                let mut page = project.post("endpoints/grouped", body)?;
                answers::endpoints(&mut page);
                Ok(page)
            }
            Self::MarkSlow {
                endpoint,
                offset_ms,
                reason,
            } => {
                let (about, done) = match offset_ms {
                    0 => (
                        format!("About to remove the expected-slow mark from {endpoint:?}."),
                        format!("Removed the expected-slow mark from {endpoint}."),
                    ),
                    ms => (
                        format!("About to set the accepted latency of {endpoint:?} to {ms}ms."),
                        format!("Set the accepted latency of {endpoint} to {ms}ms."),
                    ),
                };
                context.confirm(&[about])?;
                let body = json!({"endpoint": endpoint, "offsetMs": offset_ms, "reason": reason});
                project.post("endpoints/slow", body)?;
                Ok(json!({
                    "action": "mark-slow",
                    "endpoint": endpoint,
                    "message": done,
                    "offsetMs": offset_ms,
                }))
            }
        }
    }
}
