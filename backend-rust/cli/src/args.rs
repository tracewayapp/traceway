use super::*;
use chrono::DateTime;
use clap::{Parser, Subcommand};

#[derive(Parser)]
#[command(version = crate::VERSION, about = "Traceway observability CLI")]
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
    Mcp,
    Setup {
        #[command(subcommand)]
        action: setup::Action,
    },
    Pages {
        #[command(subcommand)]
        action: PageCmd,
    },
    /// Traceway Cloud's AI SRE agent: status, reports, investigate an issue, turn it on or off
    Sre {
        #[command(subcommand)]
        action: sre::Action,
    },
    Opamp {
        #[command(subcommand)]
        action: sdk::Command,
    },
    Tasks {
        #[command(subcommand)]
        action: ShowCmd,
    },
    Traces {
        #[command(subcommand)]
        action: ShowCmd,
    },
    AiTraces {
        #[command(subcommand)]
        action: ShowCmd,
    },
    Sessions {
        #[command(subcommand)]
        action: SessionCmd,
    },
    Dashboards {
        #[command(subcommand)]
        action: documents::Dashboards,
    },
    PostMortems {
        #[command(subcommand)]
        action: documents::PostMortems,
    },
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
pub enum ShowCmd {
    Show {
        id: String,
        #[arg(long)]
        recorded_at: Option<String>,
    },
}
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
    pub fn body(&self, session: bool) -> Result {
        let order =
            self.order_by
                .as_deref()
                .unwrap_or(if session { "startedAt" } else { "duration" });
        if !matches!(self.sort_direction.as_str(), "asc" | "desc")
            || !matches!(
                (session, order),
                (_, "duration") | (true, "startedAt") | (false, "recordedAt" | "statusCode")
            )
        {
            return Err(usage("invalid sort option"));
        }
        let (from, to) = self.range.resolve()?;
        Ok(
            json!({"fromDate":from,"toDate":to,"orderBy":order,"sortDirection":self.sort_direction,"search":self.search,"pagination":self.pagination.body()?}),
        )
    }
}
#[derive(Subcommand)]
pub enum SessionCmd {
    List(Rows),
    Show {
        id: String,
        #[arg(long)]
        started_at: Option<String>,
    },
}
#[derive(Subcommand)]
pub enum EndpointCmd {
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
    #[arg(long, allow_hyphen_values = true)]
    since: Option<String>,
    #[arg(long, allow_hyphen_values = true)]
    from: Option<String>,
    #[arg(long, allow_hyphen_values = true)]
    to: Option<String>,
}
impl Range {
    pub fn from_mcp(v: &Value) -> Self {
        let get = |k: &str| v[k].as_str().filter(|s| !s.is_empty()).map(String::from);
        Self {
            since: get("since"),
            from: get("from"),
            to: get("to"),
        }
    }
    /// Go's `timerange.Resolve`, with its error texts.
    fn go(&self) -> std::result::Result<(String, String), String> {
        let get = |v: &Option<String>| v.clone().unwrap_or_default();
        let (since, from, to) = (get(&self.since), get(&self.from), get(&self.to));
        let invalid = |e: &str| format!("invalid time range: {e}");
        if !since.is_empty() && (!from.is_empty() || !to.is_empty()) {
            return Err(invalid("since cannot be combined with from/to"));
        }
        if from.is_empty() != to.is_empty() {
            return Err(invalid("from and to must be used together"));
        }
        if !from.is_empty() {
            let start = gotime::parse(&from).map_err(|e| invalid(&format!("from: {e}")))?;
            let end = gotime::parse(&to).map_err(|e| invalid(&format!("to: {e}")))?;
            if end < start {
                return Err(invalid("from must not be after to"));
            }
            return Ok((from, to));
        }
        let nanos = if since.is_empty() {
            3_600_000_000_000
        } else {
            relative(&since).map_err(|e| invalid(&format!("since: {e}")))?
        };
        let to = Utc::now();
        let from = to - chrono::Duration::nanoseconds(nanos);
        Ok((from.to_rfc3339(), to.to_rfc3339()))
    }
    pub fn resolve(&self) -> Result<(String, String)> {
        self.go().map_err(|e| {
            let mut f = bare(2, "invalid_time_range", e);
            f.hint =
                "use --since DURATION (e.g. 1h, 24h, 7d) or --from RFC3339 --to RFC3339".into();
            f
        })
    }
    pub fn resolve_mcp(&self) -> Result<(String, String)> {
        self.go().map_err(|e| {
            usage(format!(
                "{e}. Use since like 30m, 1h, 7d (units s/m/h and integer d only), or from+to as RFC3339; not both"
            ))
        })
    }
}
/// Go's `timerange.ParseRelativeDuration`: integer days, else `time.ParseDuration`.
fn relative(s: &str) -> std::result::Result<i64, String> {
    if let Some(prefix) = s.strip_suffix('d') {
        let n: i64 = prefix
            .parse()
            .map_err(|_| format!("invalid duration {}", quote(s)))?;
        if n <= 0 {
            return Err(format!("invalid duration {}: must be positive", quote(s)));
        }
        return n
            .checked_mul(86_400_000_000_000)
            .ok_or_else(|| format!("invalid duration {}", quote(s)));
    }
    let d = duration(s)?;
    if d < 0 {
        return Err(format!(
            "invalid duration {}: must not be negative",
            quote(s)
        ));
    }
    Ok(d)
}
/// Go's `time.ParseDuration`, in nanoseconds.
fn duration(orig: &str) -> std::result::Result<i64, String> {
    let invalid = || format!("time: invalid duration {}", quote(orig));
    let mut s = orig;
    let mut negative = false;
    if let Some(c @ ('-' | '+')) = s.chars().next() {
        negative = c == '-';
        s = &s[1..];
    }
    if s == "0" {
        return Ok(0);
    }
    if s.is_empty() {
        return Err(invalid());
    }
    let mut total: u64 = 0;
    while !s.is_empty() {
        if !s.starts_with(|c: char| c == '.' || c.is_ascii_digit()) {
            return Err(invalid());
        }
        let digits = s.bytes().take_while(u8::is_ascii_digit).count();
        let mut whole: u64 = 0;
        for b in s[..digits].bytes() {
            whole = whole
                .checked_mul(10)
                .and_then(|v| v.checked_add((b - b'0') as u64))
                .filter(|v| *v <= 1 << 63)
                .ok_or_else(invalid)?;
        }
        s = &s[digits..];
        let (mut fraction, mut scale, mut fractional) = (0u64, 1f64, 0);
        if let Some(rest) = s.strip_prefix('.') {
            fractional = rest.bytes().take_while(u8::is_ascii_digit).count();
            let mut overflow = false;
            for b in rest[..fractional].bytes() {
                if overflow {
                    continue;
                }
                match fraction
                    .checked_mul(10)
                    .and_then(|v| v.checked_add((b - b'0') as u64))
                    .filter(|v| *v <= 1 << 63)
                {
                    Some(v) => {
                        fraction = v;
                        scale *= 10.;
                    }
                    None => overflow = true,
                }
            }
            s = &rest[fractional..];
        }
        if digits == 0 && fractional == 0 {
            return Err(invalid());
        }
        let unit_len = s
            .find(|c: char| c == '.' || c.is_ascii_digit())
            .unwrap_or(s.len());
        if unit_len == 0 {
            return Err(format!("time: missing unit in duration {}", quote(orig)));
        }
        let unit = &s[..unit_len];
        s = &s[unit_len..];
        let per: u64 = match unit {
            "ns" => 1,
            "us" | "\u{b5}s" | "\u{3bc}s" => 1_000,
            "ms" => 1_000_000,
            "s" => 1_000_000_000,
            "m" => 60_000_000_000,
            "h" => 3_600_000_000_000,
            _ => {
                return Err(format!(
                    "time: unknown unit {} in duration {}",
                    quote(unit),
                    quote(orig)
                ));
            }
        };
        if whole > (1 << 63) / per {
            return Err(invalid());
        }
        let mut v = whole * per;
        if fraction > 0 {
            v = v
                .checked_add((fraction as f64 * (per as f64 / scale)) as u64)
                .filter(|v| *v <= 1 << 63)
                .ok_or_else(invalid)?;
        }
        total = total
            .checked_add(v)
            .filter(|v| *v <= 1 << 63)
            .ok_or_else(invalid)?;
    }
    if negative {
        return Ok((total as i128).wrapping_neg() as i64);
    }
    if total > i64::MAX as u64 {
        return Err(invalid());
    }
    Ok(total as i64)
}
#[derive(clap::Args)]
pub struct LogQuery {
    #[command(flatten)]
    range: Range,
    #[arg(long)]
    page: Option<u32>,
    #[arg(long)]
    page_size: Option<u32>,
    #[arg(long)]
    service: Option<String>,
    #[arg(long)]
    min_severity: Option<u8>,
    #[arg(long)]
    trace_id: Option<String>,
    #[arg(long)]
    search: Option<String>,
    #[arg(long)]
    search_type: Option<String>,
    #[arg(long)]
    order_by: Option<String>,
    #[arg(long)]
    sort_direction: Option<String>,
    #[arg(long)]
    logql: Option<String>,
    #[arg(long)]
    limit: Option<i64>,
    #[arg(long)]
    step: Option<String>,
}
impl LogQuery {
    pub fn newest_first(&self) -> bool {
        self.sort_direction.as_deref() != Some("asc")
    }
    pub fn logql(&self) -> Result<Option<Value>> {
        let Some(query) = self
            .logql
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
        else {
            if self.limit.is_some() || self.step.is_some() {
                return Err(usage("--limit and --step require --logql"));
            }
            return Ok(None);
        };
        if self.page.is_some()
            || self.page_size.is_some()
            || self.service.is_some()
            || self.min_severity.is_some()
            || self.trace_id.is_some()
            || self.search.is_some()
            || self.order_by.is_some()
            || self.search_type.is_some()
        {
            return Err(usage(
                "write filters in the LogQL expression and use --limit for the number of lines",
            ));
        }
        let limit = self.limit.unwrap_or(100);
        if !(1..=5000).contains(&limit) {
            return Err(usage("--limit must be between 1 and 5000"));
        }
        let direction = match self.sort_direction.as_deref() {
            Some("asc") => "forward",
            None | Some("desc") => "backward",
            _ => return Err(usage("--sort-direction must be asc or desc")),
        };
        let (start, end) = self.range.resolve()?;
        let ns = |s: &str| {
            DateTime::parse_from_rfc3339(s)
                .ok()
                .and_then(|d| d.timestamp_nanos_opt())
                .ok_or_else(|| usage("time outside nanosecond range"))
        };
        let mut body = json!({"query":query,"direction":direction,"limit":limit,"start":ns(&start)?,"end":ns(&end)?});
        if let Some(step) = self
            .step
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            body["step"] = json!(step)
        }
        Ok(Some(body))
    }
    pub fn body(&self) -> Result {
        let (from, to) = self.range.resolve()?;
        let page = self.page.unwrap_or(1);
        let size = self.page_size.unwrap_or(50);
        let search_type = self.search_type.as_deref().unwrap_or("body");
        let direction = self.sort_direction.as_deref().unwrap_or("desc");
        if page == 0 {
            return Err(usage("--page must be 1 or greater"));
        }
        if !(1..=100).contains(&size) {
            return Err(usage("--page-size must be between 1 and 100"));
        }
        if !matches!(search_type, "body" | "attribute") {
            return Err(usage("--search-type must be body or attribute"));
        }
        if !matches!(direction, "asc" | "desc") {
            return Err(usage("--sort-direction must be asc or desc"));
        }
        Ok(
            json!({"fromDate":from,"toDate":to,"serviceName":self.service.as_deref().unwrap_or_default(),"minSeverity":self.min_severity.unwrap_or(0),
            "traceId":self.trace_id.as_deref().unwrap_or_default(),"search":self.search.as_deref().unwrap_or_default(),"searchType":search_type,"orderBy":self.order_by.as_deref().unwrap_or("timestamp"),
            "sortDirection":direction,"pagination":{"page":page,"pageSize":size}}),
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
    #[arg(long, value_parser = csv_flag)]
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
        let mut tags = json!({});
        for pair in &csv_values(&self.tag) {
            let (k, v) = pair
                .split_once('=')
                .filter(|(k, _)| !k.is_empty())
                .ok_or_else(|| {
                    usage_hint(
                        format!("invalid --tag {}: expected key=value", quote(pair)),
                        "use --tag key=value (repeatable)",
                    )
                })?;
            tags[k] = json!(v)
        }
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

#[derive(Subcommand)]
pub enum PageCmd {
    List {
        #[arg(long,default_value="active",value_parser=["active","open","acknowledged","resolved"])]
        status: String,
        #[command(flatten)]
        pagination: Pagination,
    },
    Show {
        id: String,
    },
    Ack {
        id: String,
    },
    Resolve {
        id: String,
        #[arg(long)]
        archive_issue: bool,
    },
}
