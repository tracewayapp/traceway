use super::*;
use chrono::DateTime;
use clap::{Parser, Subcommand};

#[derive(Parser)]
#[command(version = "dev", about = "Traceway observability CLI")]
pub struct Args {
    #[arg(long, global = true)]
    pub profile: Option<String>,
    #[arg(long, global = true)]
    pub project: Option<String>,
    #[arg(short,long,global=true,value_parser=["json","yaml","table"])]
    pub output: Option<String>,
    #[arg(long, global = true, default_value = "")]
    pub fields: String,
    #[arg(long, global = true)]
    pub yes: bool,
    #[command(subcommand)]
    pub cmd: Cmd,
}
#[derive(Subcommand)]
pub enum Cmd {
    #[command(flatten)]
    Operation(operations::Invocation),
    Login(Login),
    Logout,
    Version,
    Profiles {
        #[command(subcommand)]
        action: Choose,
    },
    OrganizationMembers {
        #[command(subcommand)]
        action: MembersCmd,
    },
    Projects {
        #[command(subcommand)]
        action: Choose,
    },
    Tokens {
        #[command(subcommand)]
        action: TokenCmd,
    },
    Exceptions {
        #[command(subcommand)]
        action: ExceptionCmd,
    },
    Logs {
        #[command(subcommand)]
        action: LogCmd,
    },
    Metrics {
        #[command(subcommand)]
        action: MetricCmd,
    },
    Endpoints {
        #[command(subcommand)]
        action: EndpointCmd,
    },
}
#[derive(Subcommand)]
pub enum Choose {
    List,
    Use { id: String },
}
#[derive(Subcommand)]
pub enum LogCmd {
    Query(LogQuery),
}
#[derive(Subcommand)]
pub enum MetricCmd {
    Query(MetricQuery),
    Discover {
        #[command(flatten)]
        range: Range,
        #[arg(long)]
        name: Option<String>,
        #[arg(long)]
        key: Option<String>,
    },
}
#[derive(Subcommand)]
pub enum EndpointCmd {
    Slow {
        endpoint: String,
    },
    List {
        #[command(flatten)]
        range: Range,
        #[arg(long, default_value_t = 1)]
        page: u32,
        #[arg(long, default_value_t = 50)]
        page_size: u32,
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
#[derive(clap::Args)]
pub struct Login {
    #[arg(long)]
    pub no_browser: bool,
    #[arg(long)]
    pub url: Option<String>,
    #[arg(long)]
    pub username: Option<String>,
    #[arg(long)]
    pub password_stdin: bool,
    #[arg(long)]
    pub password: bool,
    #[arg(long)]
    pub token: Option<String>,
    #[arg(long)]
    pub token_stdin: bool,
}
#[derive(clap::Args)]
pub struct Range {
    #[arg(long)]
    since: Option<String>,
    #[arg(long)]
    from: Option<String>,
    #[arg(long)]
    to: Option<String>,
}
impl Range {
    pub fn resolve(&self) -> Result<(String, String)> {
        let bad = || {
            fail(
                2,
                "invalid_time_range",
                "use --since DURATION or --from RFC3339 --to RFC3339",
            )
        };
        match (&self.since, &self.from, &self.to) {
            (None, Some(a), Some(b)) => {
                let start = DateTime::parse_from_rfc3339(a).map_err(|_| bad())?;
                let end = DateTime::parse_from_rfc3339(b).map_err(|_| bad())?;
                if start > end {
                    return Err(bad());
                }
                Ok((a.clone(), b.clone()))
            }
            (since, None, None) => {
                let s = since.as_deref().unwrap_or("1h");
                if s.contains('d')
                    && !s
                        .strip_suffix('d')
                        .is_some_and(|v| v.parse::<u32>().is_ok_and(|n| n > 0))
                {
                    return Err(bad());
                }
                let delta = humantime::parse_duration(s).map_err(|_| bad())?;
                let to = Utc::now();
                let from = to
                    .checked_sub_signed(chrono::Duration::from_std(delta).map_err(|_| bad())?)
                    .ok_or_else(bad)?;
                Ok((from.to_rfc3339(), to.to_rfc3339()))
            }
            _ => Err(bad()),
        }
    }
}
#[derive(clap::Args)]
pub struct LogQuery {
    #[command(flatten)]
    range: Range,
    #[arg(long, default_value_t = 1)]
    page: u32,
    #[arg(long, default_value_t = 50)]
    page_size: u32,
    #[arg(long, default_value = "")]
    service: String,
    #[arg(long, default_value_t = 0)]
    min_severity: u8,
    #[arg(long, default_value = "")]
    trace_id: String,
    #[arg(long, default_value = "")]
    search: String,
    #[arg(long, default_value = "body")]
    search_type: String,
    #[arg(long, default_value = "timestamp")]
    order_by: String,
    #[arg(long, default_value = "desc")]
    sort_direction: String,
}
impl LogQuery {
    pub fn body(&self) -> Result {
        let (from, to) = self.range.resolve()?;
        if self.page == 0 {
            return Err(usage("--page must be 1 or greater"));
        }
        if !(1..=100).contains(&self.page_size) {
            return Err(usage("--page-size must be between 1 and 100"));
        }
        if !matches!(self.search_type.as_str(), "body" | "attribute") {
            return Err(usage("--search-type must be body or attribute"));
        }
        if !matches!(self.sort_direction.as_str(), "asc" | "desc") {
            return Err(usage("--sort-direction must be asc or desc"));
        }
        Ok(
            json!({"fromDate":from,"toDate":to,"serviceName":self.service,"minSeverity":self.min_severity,
            "traceId":self.trace_id,"search":self.search,"searchType":self.search_type,"orderBy":self.order_by,
            "sortDirection":self.sort_direction,"pagination":{"page":self.page,"pageSize":self.page_size}}),
        )
    }
}
#[derive(clap::Args)]
pub struct MetricQuery {
    #[command(flatten)]
    range: Range,
    #[arg(long, default_value = "")]
    name: String,
    #[arg(long, default_value = "")]
    promql: String,
    #[arg(long)]
    aggregation: Option<String>,
    #[arg(long)]
    threshold: Option<f64>,
    #[arg(long)]
    whole_range: bool,
    #[arg(long, value_delimiter = ',')]
    tag: Vec<String>,
    #[arg(long)]
    group_by: Option<String>,
    #[arg(long, default_value_t = 0)]
    interval_minutes: i64,
}
impl MetricQuery {
    pub fn body(&self) -> Result {
        let (from, to) = self.range.resolve()?;
        let promql = self.promql.trim();
        if self.name.is_empty() == promql.is_empty() {
            return Err(usage("pass --name or --promql"));
        }
        let mut tags = json!({});
        for pair in &self.tag {
            let (k, v) = pair
                .split_once('=')
                .filter(|(k, _)| !k.is_empty())
                .ok_or_else(|| usage("use --tag key=value"))?;
            tags[k] = json!(v)
        }
        let mut item = if promql.is_empty() {
            let agg = self.aggregation.as_deref().unwrap_or("avg");
            if !matches!(
                agg,
                "avg"
                    | "min"
                    | "max"
                    | "sum"
                    | "count"
                    | "last"
                    | "rate"
                    | "p50"
                    | "p75"
                    | "p90"
                    | "p95"
                    | "p99"
                    | "good_ratio"
            ) {
                return Err(usage("invalid --aggregation"));
            }
            if self.threshold.is_some() && agg != "good_ratio" {
                return Err(usage(
                    "--threshold only applies to --aggregation good_ratio",
                ));
            }
            json!({"name":self.name,"aggregation":agg,"groupBy":self.group_by.as_deref().unwrap_or(""),"threshold":self.threshold})
        } else {
            if self.aggregation.is_some() || self.group_by.is_some() || self.threshold.is_some() {
                return Err(usage("write aggregation and grouping in --promql"));
            }
            json!({"type":"promql","query":promql})
        };
        item["tagFilters"] = tags;
        Ok(
            json!({"from":from,"to":to,"intervalMinutes":self.interval_minutes,"wholeRange":self.whole_range,"queries":[item]}),
        )
    }
}

#[derive(clap::Args)]
pub struct Pagination {
    #[arg(long, default_value_t = 1)]
    page: u32,
    #[arg(long, default_value_t = 50)]
    page_size: u32,
}
impl Pagination {
    pub fn body(&self) -> Result {
        if self.page == 0 || !(1..=100).contains(&self.page_size) {
            return Err(usage("invalid pagination"));
        }
        Ok(json!({"page":self.page,"pageSize":self.page_size}))
    }
}

#[derive(Subcommand)]
pub enum ExceptionCmd {
    Archive {
        #[arg(required = true)]
        hashes: Vec<String>,
    },
    Unarchive {
        #[arg(required = true)]
        hashes: Vec<String>,
    },
    List {
        #[command(flatten)]
        range: Range,
        #[command(flatten)]
        pagination: Pagination,
        #[arg(long, default_value = "lastSeen")]
        order_by: String,
        #[arg(long, default_value = "")]
        search: String,
        #[arg(long, default_value = "text")]
        search_type: String,
        #[arg(long)]
        include_archived: bool,
    },
    Show {
        hash: String,
        #[command(flatten)]
        pagination: Pagination,
    },
    Occurrence {
        id: String,
        #[arg(long)]
        recorded_at: Option<String>,
    },
}

#[derive(Subcommand)]
pub enum TokenCmd {
    List,
    Create {
        #[arg(long, default_value = "")]
        name: String,
        #[arg(long)]
        expires_in_days: Option<i64>,
    },
}

#[derive(Subcommand)]
pub enum MembersCmd {
    List {
        #[arg(long)]
        organization: Option<String>,
    },
}
