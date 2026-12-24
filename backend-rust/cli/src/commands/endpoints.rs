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
    Show {
        id: String,
        #[arg(long)]
        recorded_at: Option<String>,
    },
    Requests {
        endpoint: String,
        #[command(flatten)]
        rows: Rows,
    },
    Chart {
        #[command(flatten)]
        range: Range,
        #[arg(long, default_value = "p95")]
        metric_type: String,
        #[arg(long, default_value_t = 0)]
        interval_minutes: i64,
    },
    Slow {
        endpoint: String,
    },
    List {
        #[command(flatten)]
        range: Range,
        #[command(flatten)]
        pagination: Pagination,
        #[arg(long, default_value = "")]
        search: String,
        #[arg(long, default_value = "impact")]
        order_by: String,
        #[arg(long, default_value = "desc")]
        sort_direction: String,
    },
    MarkSlow {
        endpoint: String,
        #[arg(long)]
        offset_ms: u32,
        #[arg(long, default_value = "")]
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
