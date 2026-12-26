use super::{Context, Project};
use crate::{
    answers,
    args::{Pagination, one_of},
    error::{Failure, Kind, Result, usage},
    session::Session,
    time::{self, Range, stamp},
};
use chrono::{TimeDelta, Utc};
use serde_json::json;

const PATH: &str = "exception-stack-traces";

#[derive(clap::Subcommand)]
pub enum Command {
    /// Archive one or more exception groups
    Archive {
        /// Hashes of the exception groups, from "exceptions list"
        #[arg(required = true)]
        hashes: Vec<String>,
    },
    /// Unarchive one or more exception groups
    Unarchive {
        /// Hashes of the exception groups, from "exceptions list"
        #[arg(required = true)]
        hashes: Vec<String>,
    },
    /// List recent exception groups
    List {
        #[command(flatten)]
        range: Range,
        #[command(flatten)]
        pagination: Pagination,
        /// Sort field (lastSeen, firstSeen, count)
        #[arg(long, default_value = "lastSeen")]
        order_by: String,
        /// Free-text search filter
        #[arg(long, default_value = "", hide_default_value = true)]
        search: String,
        /// Search type: text or regex
        #[arg(long, default_value = "text")]
        search_type: String,
        /// Include archived exceptions
        #[arg(long)]
        include_archived: bool,
    },
    /// Show a single exception group with its occurrences
    Show {
        /// Full hash from "exceptions list", or a unique prefix of it (at least 4 hex characters) among the groups seen in the last 30 days
        hash: String,
        #[command(flatten)]
        pagination: Pagination,
    },
    /// Show one exception occurrence by id (fast, time-bounded)
    ///
    /// Unlike "exceptions show <hash>" (which groups by stack-trace hash and paginates
    /// occurrences), this resolves one occurrence directly and additionally returns its
    /// linked sessionId and an inline session recording.
    ///
    /// --recorded-at is REQUIRED. Occurrences live in a daily-partitioned table; the
    /// timestamp bounds the lookup to a window around it so ClickHouse prunes
    /// partitions instead of scanning all of them. Source it from the dashboard URL's
    /// t= param (/issues/<hash>/<id>?t=...), an "exceptions show" occurrence's
    /// recordedAt, or a notification's "Occurred at" (convert "2006-01-02 15:04:05 UTC"
    /// to RFC3339, i.e. "2006-01-02T15:04:05Z").
    #[command(verbatim_doc_comment)]
    Occurrence {
        /// Occurrence UUID
        id: String,
        /// Occurrence timestamp, RFC3339 (required; from the URL t= param or a notification's Occurred at)
        #[arg(long)]
        recorded_at: Option<String>,
    },
}

/// The column behind the name of an order.
pub fn column(order_by: &str) -> Option<&'static str> {
    match order_by {
        "lastSeen" => Some("last_seen"),
        "firstSeen" => Some("first_seen"),
        "count" => Some("count"),
        _ => None,
    }
}

impl Command {
    pub fn run(&self, context: &Context) -> Result {
        let mut project = context.project()?;
        match self {
            Self::Archive { hashes } => change(context, project, "archive", hashes),
            Self::Unarchive { hashes } => change(context, project, "unarchive", hashes),
            Self::List {
                range,
                pagination,
                order_by,
                search,
                search_type,
                include_archived,
            } => {
                let (from, to) = range.resolve()?;
                one_of("--search-type", search_type, &["text", "regex"])?;
                let column = column(order_by).ok_or_else(|| {
                    usage("--order-by must be one of: lastSeen, firstSeen, count")
                })?;
                let body = json!({
                    "fromDate": stamp(from),
                    "toDate": stamp(to),
                    "pagination": pagination.body()?,
                    "orderBy": column,
                    "search": search,
                    "searchType": search_type,
                    "includeArchived": include_archived,
                });
                project.post(PATH, body)
            }
            Self::Show { hash, pagination } => {
                if hash.is_empty() || !hash.bytes().all(|b| b.is_ascii_hexdigit()) {
                    return Err(usage(format!("invalid exception hash {hash:?}")));
                }
                let hash = hash.to_ascii_lowercase();
                let body = json!({"pagination": pagination.body()?});
                let mut answer = match project.post(&format!("{PATH}/{hash}"), body.clone()) {
                    Err(e) if e.kind == Kind::NotFound && (4..16).contains(&hash.len()) => {
                        let hash = find(context, &mut project, &hash, e)?;
                        project.post(&format!("{PATH}/{hash}"), body)?
                    }
                    answer => answer?,
                };
                answers::exception(&mut answer);
                Ok(answer)
            }
            Self::Occurrence { id, recorded_at } => {
                let recorded_at = recorded_at
                    .as_deref()
                    .ok_or_else(|| usage("--recorded-at is required"))?;
                time::parse(recorded_at).map_err(|e| usage(format!("--recorded-at: {e}")))?;
                if id.is_empty() || !id.bytes().all(|b| b.is_ascii_hexdigit() || b == b'-') {
                    return Err(usage(format!("invalid exception id {id:?}")));
                }
                let body = json!({"recordedAt": recorded_at});
                let mut answer = project.post(&format!("{PATH}/by-id/{id}"), body)?;
                answers::occurrence(&mut answer["exception"]);
                Ok(answer)
            }
        }
    }
}

fn change(
    context: &Context,
    mut project: Project<Session>,
    action: &str,
    hashes: &[String],
) -> Result {
    let count = hashes.len();
    let mut summary = vec![format!("About to {action} {count} exception group(s):")];
    summary.extend(hashes.iter().map(|hash| format!("  - {hash}")));
    context.confirm(&summary)?;
    project.post(&format!("{PATH}/{action}"), json!({"hashes": hashes}))?;
    Ok(json!({"action": action, "count": count, "hashes": hashes}))
}

/// Finds the one recent exception group whose hash starts like this.
fn find(
    context: &Context,
    project: &mut Project<Session>,
    prefix: &str,
    not_found: Failure,
) -> Result<String> {
    const PAGE_SIZE: usize = 100;
    let now = Utc::now();
    let start = prefix.to_ascii_lowercase();
    let mut found = vec![];
    for page in 1..=10 {
        let body = json!({
            "fromDate": stamp(now - TimeDelta::days(30)),
            "toDate": stamp(now),
            "orderBy": "last_seen",
            "pagination": {"page": page, "pageSize": PAGE_SIZE},
            "includeArchived": true,
        });
        let answer = project.post(PATH, body)?;
        let rows = answer["data"].as_array().map_or(&[][..], Vec::as_slice);
        let hashes = rows.iter().filter_map(|row| row["exceptionHash"].as_str());
        found.extend(
            hashes
                .filter(|hash| hash.starts_with(&start))
                .map(String::from),
        );
        let pages = answer["pagination"]["totalPages"].as_u64().unwrap_or(0);
        if rows.len() < PAGE_SIZE || page >= pages {
            break;
        }
    }
    let binary = context.edition.binary();
    match &found[..] {
        [] => Err(not_found.hint(format!(
            "no exception group of the last 30 days starts with {prefix}; {binary} exceptions list --since 30d prints the full hashes"
        ))),
        [hash] => Ok(hash.clone()),
        hashes => Err(usage(format!(
            "exception hash prefix {prefix:?} matches {} groups: {}",
            hashes.len(),
            hashes.join(", ")
        ))
        .hint(format!(
            "pass more characters of the hash, or the full hash from {binary} exceptions list"
        ))),
    }
}
