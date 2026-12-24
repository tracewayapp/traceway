use super::*;
use axum::{extract::State, routing::post};
use gobind::Go;
use http::{
    endpoint::{Role, allow},
    extract::Body,
    page::{self as paging, Paginated},
};

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Page {
    pub page: usize,
    pub page_size: usize,
}
impl Page {
    pub fn offset(&self) -> Result<usize> {
        if self.page == 0 || !(1..=100).contains(&self.page_size) {
            return Err(invalid());
        }
        (self.page - 1)
            .checked_mul(self.page_size)
            .filter(|n| *n <= i64::MAX as usize)
            .ok_or_else(invalid)
    }
    /// Go's paginationFromQuery: strconv.Atoi, which clamps a number past the int range, read
    /// with defaults, and an offset in a wrapping int that the store reads as 0 when negative.
    pub fn from_query(query: &Query) -> Self {
        let param = |key: &str, default: i64| {
            let raw = get(query, key);
            let digits = raw.strip_prefix(['+', '-']).unwrap_or(raw);
            let n = if !digits.is_empty() && digits.bytes().all(|b| b.is_ascii_digit()) {
                let clamped = if raw.starts_with('-') {
                    i64::MIN
                } else {
                    i64::MAX
                };
                raw.parse::<i64>().unwrap_or(clamped)
            } else {
                0
            };
            if n < 1 { default } else { n }
        };
        Page {
            page: param("page", 1) as usize,
            page_size: param("pageSize", 25).min(100) as usize,
        }
    }
    pub fn go_offset(&self) -> usize {
        (self.page as i64 - 1)
            .wrapping_mul(self.page_size as i64)
            .max(0) as usize
    }
    pub fn response(&self, count: usize) -> Value {
        json!({"page":self.page,"pageSize":self.page_size,"total":count,"totalPages":count.div_ceil(self.page_size)})
    }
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
    pagination: paging::Page,
}

pub fn routes() -> axum::Router<Arc<App>> {
    use Role::Project;
    axum::Router::new()
        .route(
            "/api/endpoints/grouped",
            post(allow(Project, endpoints).agents_read()),
        )
        .route(
            "/api/tasks/grouped",
            post(allow(Project, tasks).agents_read()),
        )
}

fn endpoints(
    State(app): State<Arc<App>>,
    project: account::Project,
    Body(mut list): Body<List>,
) -> Result<Json<Paginated<Value>>> {
    list.method_filter = details::method(&list.method_filter)?;
    let _failing = monitoring::error_context("error loading stats");
    let _loading = monitoring::span("loading grouped endpoints");
    list.read(&app, &project.id, false)
}

fn tasks(
    State(app): State<Arc<App>>,
    project: account::Project,
    Body(mut list): Body<List>,
) -> Result<Json<Paginated<Value>>> {
    list.method_filter.clear();
    let _failing = monitoring::error_context("error loading stats by name");
    let _loading = monitoring::span("loading grouped tasks");
    list.read(&app, &project.id, true)
}

impl List {
    fn read(self, app: &App, project: &str, task: bool) -> Result<Json<Paginated<Value>>> {
        let page = self.pagination.check()?;
        let (table, column) = if task {
            ("tasks_v2", "e.task_name")
        } else {
            ("endpoints_v2", "e.endpoint")
        };
        let mut scope = Scope::new(table, project, self.from_date, self.to_date);
        scope.filter(column, &self.search, &self.root_filter, &self.method_filter);
        let order = match self.order_by.as_str() {
            known @ ("count" | "last_seen" | "p50_duration" | "p95_duration" | "avg_duration"
            | "impact") => known,
            "p99_duration" if !task => "p99_duration",
            _ => "impact",
        };
        let db = app.view(None)?;
        let ascending = self.sort_direction == "asc";
        let (groups, mut count) = Stats::page(
            &db,
            task,
            &scope,
            order,
            ascending,
            page.offset(),
            page.size(),
        )?;
        if cfg!(feature = "pgch") {
            count = scope.count(&db, &format!("uniq({column})"))?
        }
        Ok(Json(Paginated {
            data: groups.into_iter().map(|group| group.result(task)).collect(),
            pagination: page.of(count),
        }))
    }
}

pub const SEARCH: gobind::Fields = &[
    ("fromDate", Go::Time),
    ("toDate", Go::Time),
    ("orderBy", Go::Text),
    ("sortDirection", Go::Text),
    ("pagination", gobind::PAGE),
    ("search", Go::Text),
    ("rootFilter", Go::Text),
    ("methodFilter", Go::Text),
];
/// `column` contains the bound text whatever its case, as Go asks each store.
pub fn contains(column: &str) -> String {
    if cfg!(feature = "pgch") {
        format!("positionCaseInsensitive({column},?)>0")
    } else {
        format!("instr(lower({column}),lower(?))>0")
    }
}
pub fn tally(test: &str) -> String {
    format!("CAST(sum(CASE WHEN {test} THEN 1 ELSE 0 END) AS BIGINT)")
}
/// SQLite has no quantile function: it selects 0 here and `runs` reads the durations.
pub fn quantile(column: &str, q: f64) -> String {
    if cfg!(feature = "pgch") {
        format!("quantile({q})({column})")
    } else if cfg!(feature = "duckdb") {
        format!("quantile_cont({column},{q})")
    } else {
        "0".into()
    }
}
pub const QUANTILES: bool = cfg!(any(feature = "duckdb", feature = "pgch"));
pub fn percentile(sorted: &[i64], q: f64) -> f64 {
    let Some(last) = sorted.len().checked_sub(1) else {
        return 0.;
    };
    let pos = last as f64 * q;
    let (low, high) = (
        sorted[pos.floor() as usize] as f64,
        sorted[pos.ceil() as usize] as f64,
    );
    low * (1. - pos.fract()) + high * pos.fract()
}
/// Reads (number, name, duration) rows sorted by all three, holding one group's durations at a time.
pub fn runs(
    db: &telemetry::Connection,
    sql: &str,
    args: &[String],
    mut each: impl FnMut(i64, String, &[i64]),
) -> Result<()> {
    let mut stmt = db.prepare(&format!("{sql} ORDER BY 1,2,3"))?;
    let mut rows = stmt.query(telemetry::params_from_iter(args.iter()))?;
    let mut group = None;
    let mut durations = vec![];
    while let Some(r) = rows.next()? {
        let key = (r.get(0)?, r.get::<_, String>(1)?);
        if group.as_ref() != Some(&key)
            && let Some((n, name)) = group.replace(key)
        {
            each(n, name, &durations);
            durations.clear();
        }
        durations.push(r.get(2)?);
    }
    if let Some((n, name)) = group {
        each(n, name, &durations)
    }
    Ok(())
}
/// The runs of a list: `e` is the table, whose name column is `column`.
pub struct Scope {
    pub from: String,
    pub args: Vec<String>,
}
impl Scope {
    pub fn new(table: &str, id: &str, from: DateTime<Utc>, to: DateTime<Utc>) -> Self {
        Scope {
            from: format!("FROM {table} e WHERE e.project_id=? AND e.recorded_at BETWEEN ? AND ?"),
            args: vec![id.into(), stamp(from), stamp(to)],
        }
    }
    pub fn and(&mut self, test: &str, args: impl IntoIterator<Item = String>) {
        self.from += " AND ";
        self.from += test;
        self.args.extend(args);
    }
    pub fn filter(&mut self, column: &str, search: &str, root: &str, method: &str) {
        if !search.is_empty() {
            self.and(&contains(column), [search.into()])
        }
        match root {
            "root" => self.and("e.is_root=1", []),
            "non_root" => self.and("e.is_root=0", []),
            _ => {}
        }
        if !method.is_empty() {
            let prefix = format!("{} ", method.to_uppercase());
            let test = format!("upper(substr({column},1,{}))=?", prefix.len());
            self.and(&test, [prefix])
        }
    }
    pub fn count(&self, db: &telemetry::Connection, what: &str) -> telemetry::Result<usize> {
        db.prepare(&format!("SELECT {what} {}", self.from))?
            .query_row(telemetry::params_from_iter(self.args.iter()), |r| r.get(0))
    }
}
struct Stats {
    name: String,
    count: i64,
    p50: f64,
    p95: f64,
    p99: f64,
    avg: f64,
    last: String,
    root: bool,
    child: bool,
    stream: bool,
    offset: i64,
    satisfied: i64,
    tolerating: i64,
    client_errors: i64,
    server_errors: i64,
}
// The score `Stats::impact` computes, for ClickHouse to order and page by.
const IMPACT: &str = "greatest(if(stream=1,0,1-(satisfied+tolerating*0.5)/total),multiIf(rate>0.33,0.75,rate>0.2,0.5,rate>0.1,0.25,0),\
if(stream=1,0,multiIf(p99-slow*1e6>8e9,0.75,p99-slow*1e6>6e9,0.5,p99-slow*1e6>3e9,0.25,0)),\
if(name!='UNMATCHED' AND total>10,multiIf(client/total>0.5,0.75,client/total>0.25,0.5,0),0),\
multiIf((rate>0.1 AND bad>=500) OR (rate>0.05 AND bad>=2000) OR (rate>0.01 AND bad>=10000),0.75,\
(rate>0.1 AND bad>=50) OR (rate>0.05 AND bad>=500) OR (rate>0.01 AND bad>=2000),0.5,\
(rate>0.05 AND bad>=50) OR (rate>0.01 AND bad>=500),0.25,0))";
impl Stats {
    /// Every group of `scope`, or on ClickHouse the page `tail` (ORDER BY and LIMIT) asks for.
    fn read(
        db: &telemetry::Connection,
        task: bool,
        scope: &Scope,
        tail: &str,
        quantile_of: fn(&[i64], f64) -> f64,
    ) -> Result<Vec<Self>> {
        let (name, status, slow) = if task {
            ("e.task_name", "0", "0")
        } else {
            ("e.endpoint", "e.status_code", "coalesce(s.offset_ms,0)")
        };
        let good = format!("750000000+{slow}*1000000");
        let fair = format!("1500000000+{slow}*1000000");
        let [p50, p95, p99] = [0.5, 0.95, 0.99].map(|q| quantile("e.duration", q));
        let (from, groups, stream) = match (task, cfg!(feature = "pgch")) {
            (true, _) => (scope.from.clone(), "e.task_name", "0"),
            (_, true) => (
                scope.from.replacen(" e WHERE", " e LEFT JOIN (SELECT * FROM slow_endpoints FINAL) s ON e.project_id=s.project_id AND e.endpoint=s.endpoint WHERE", 1),
                "e.endpoint,s.offset_ms,e.is_stream",
                "e.is_stream",
            ),
            _ => (
                scope.from.replacen(" e WHERE", " e LEFT JOIN slow_endpoints s ON e.project_id=s.project_id AND e.endpoint=s.endpoint WHERE", 1),
                "e.endpoint,s.offset_ms",
                "max(e.is_stream)",
            ),
        };
        let impact = if tail.contains("impact") {
            format!(
                ",if(stream=1,server,total-satisfied-tolerating) AS bad,bad/total AS rate,{IMPACT} AS impact"
            )
        } else {
            String::new()
        };
        let sql = format!(
            "SELECT {name} AS name,count(*) AS total,{p50} AS p50,{p95} AS p95,{p99} AS p99,avg(e.duration) AS mean,\
max(e.recorded_at) AS seen,max(e.is_root),max(CASE WHEN e.is_root=0 THEN 1 ELSE 0 END),{stream} AS stream,{slow} AS slow,\
{} AS satisfied,{} AS tolerating,{} AS client,{} AS server{impact} {from} GROUP BY {groups} {tail}",
            tally(&format!("e.duration<={good} AND {status}<500")),
            tally(&format!(
                "e.duration>{good} AND e.duration<={fair} AND {status}<500"
            )),
            tally(&format!("{status}>=400 AND {status}<500")),
            tally(&format!("{status}>=500")),
        );
        let mut groups = db
            .prepare(&sql)?
            .query_map(telemetry::params_from_iter(scope.args.iter()), |r| {
                let latency = |i| r.get::<_, Option<f64>>(i).map(Option::unwrap_or_default);
                Ok(Stats {
                    name: r.get(0)?,
                    count: r.get(1)?,
                    p50: latency(2)?,
                    p95: latency(3)?,
                    p99: latency(4)?,
                    avg: latency(5)?,
                    last: r.get(6)?,
                    root: r.get(7)?,
                    child: r.get(8)?,
                    stream: r.get(9)?,
                    offset: r.get::<_, i64>(10)? * 1_000_000,
                    satisfied: r.get(11)?,
                    tolerating: r.get(12)?,
                    client_errors: r.get(13)?,
                    server_errors: r.get(14)?,
                })
            })?
            .collect::<telemetry::Result<Vec<_>>>()?;
        if !QUANTILES {
            let mut latencies = HashMap::new();
            let sql = format!("SELECT 0,{name},e.duration {}", scope.from);
            runs(db, &sql, &scope.args, |_, name, sorted| {
                latencies.insert(name, [0.5, 0.95, 0.99].map(|q| quantile_of(sorted, q)));
            })?;
            for g in &mut groups {
                [g.p50, g.p95, g.p99] = latencies.remove(&g.name).unwrap_or_default();
            }
        }
        for g in groups.iter_mut().filter(|g| g.stream) {
            (g.p50, g.p95, g.p99, g.avg) = (0., 0., 0., 0.);
        }
        Ok(groups)
    }
    fn page(
        db: &telemetry::Connection,
        task: bool,
        scope: &Scope,
        order: &str,
        ascending: bool,
        offset: usize,
        size: usize,
    ) -> Result<(Vec<Self>, usize)> {
        let sql = match order {
            "count" => "total",
            "last_seen" => "seen",
            "p50_duration" => "p50",
            "p95_duration" => "p95",
            "p99_duration" => "p99",
            "avg_duration" => "mean",
            _ if task => "total*(p95-p50)",
            _ => "impact",
        };
        if cfg!(feature = "pgch") {
            let direction = if ascending { "ASC" } else { "DESC" };
            let tail = format!("ORDER BY {sql} {direction} LIMIT {size} OFFSET {offset}");
            let rows = Self::read(db, task, scope, &tail, percentile)?;
            return Ok((rows, 0));
        }
        let groups = Self::read(db, task, scope, "", percentile)?;
        let key = |g: &Self| match sql {
            "total" => g.count as f64,
            "seen" => {
                date(&display_date(g.last.clone())).map_or(0., |t| t.timestamp_micros() as f64)
            }
            "p50" => g.p50,
            "p95" => g.p95,
            "p99" => g.p99,
            "mean" => g.avg,
            "impact" => g.impact().0,
            _ => g.count as f64 * (g.p95 - g.p50),
        };
        let mut ranked = groups.into_iter().map(|g| (key(&g), g)).collect::<Vec<_>>();
        ranked.sort_by(|(a, _), (b, _)| {
            if ascending {
                a.total_cmp(b)
            } else {
                b.total_cmp(a)
            }
        });
        let count = ranked.len();
        let page = ranked.into_iter().skip(offset).take(size).map(|(_, g)| g);
        Ok((page.collect(), count))
    }
    fn impact(&self) -> (f64, String) {
        let total = self.count as f64;
        let bad = if self.stream {
            self.server_errors
        } else {
            self.count - self.satisfied - self.tolerating
        };
        let rate = bad as f64 / total;
        let client = self.client_errors as f64 / total;
        let apdex = if self.stream {
            0.0
        } else {
            1.0 - (self.satisfied as f64 + self.tolerating as f64 * 0.5) / total
        };
        let error_score: f64 = if rate > 0.33 {
            0.75
        } else if rate > 0.2 {
            0.5
        } else if rate > 0.1 {
            0.25
        } else {
            0.0
        };
        let client_score: f64 = if self.name == "UNMATCHED" || self.count <= 10 {
            0.0
        } else if client > 0.5 {
            0.75
        } else if client > 0.25 {
            0.5
        } else {
            0.0
        };
        let latency = (self.p99 - self.offset as f64) / 1e9;
        let slow: f64 = if latency > 8.0 {
            0.75
        } else if latency > 6.0 {
            0.5
        } else if latency > 3.0 {
            0.25
        } else {
            0.0
        };
        let volume: f64 = if (rate > 0.1 && bad >= 500)
            || (rate > 0.05 && bad >= 2000)
            || (rate > 0.01 && bad >= 10000)
        {
            0.75
        } else if (rate > 0.1 && bad >= 50)
            || (rate > 0.05 && bad >= 500)
            || (rate > 0.01 && bad >= 2000)
        {
            0.5
        } else if (rate > 0.05 && bad >= 50) || (rate > 0.01 && bad >= 500) {
            0.25
        } else {
            0.0
        };
        let score = apdex
            .max(error_score)
            .max(client_score)
            .max(slow)
            .max(volume);
        let bad = commas(bad);
        let reason = if score < 0.25 {
            if self.stream {
                "Streaming endpoint is healthy".into()
            } else {
                "Endpoint is healthy".into()
            }
        } else if slow == score {
            let secs = self.p99.trunc() / 1e9;
            if secs >= 10.0 {
                format!("P99 latency is {secs:.0}s")
            } else {
                format!("P99 latency is {secs:.1}s")
            }
        } else if volume == score {
            if self.stream {
                format!("{bad} server errors with {:.1}% error rate", rate * 100.0)
            } else {
                format!("{bad} slow or failing requests ({:.1}%)", rate * 100.0)
            }
        } else if client_score == score {
            format!(
                "{:.0}% of {}requests returning 4xx errors",
                client * 100.0,
                if self.stream { "stream " } else { "" }
            )
        } else if self.stream {
            format!(
                "{:.0}% of stream requests returning 5xx errors",
                rate * 100.0
            )
        } else {
            format!(
                "{:.0}% of requests are slow or failing",
                100.0
                    * if error_score == score {
                        rate
                    } else {
                        1.0 - self.satisfied as f64 / total
                    }
            )
        };
        (score, reason)
    }
    fn result(self, task: bool) -> Value {
        let [p50, p95, p99, avg] = [self.p50, self.p95, self.p99, self.avg].map(|v| v as i64);
        let last = display_date(self.last.clone());
        if task {
            return json!({"taskName":self.name,"count":self.count,"p50Duration":p50,"p95Duration":p95,"avgDuration":avg,
                "lastSeen":last,"hasRoot":self.root,"hasNonRoot":self.child});
        }
        let (impact, reason) = self.impact();
        json!({"endpoint":self.name,"count":self.count,"p50Duration":p50,"p95Duration":p95,"p99Duration":p99,"avgDuration":avg,
            "lastSeen":last,"impact":impact,"impactReason":reason,"isStream":self.stream,"hasRoot":self.root,"hasNonRoot":self.child})
    }
}
/// Go's formatCount.
fn commas(n: i64) -> String {
    if n >= 1_000_000 {
        return format!("{:.1}M", n as f64 / 1e6);
    }
    if n >= 1000 {
        return format!("{},{:03}", n / 1000, n % 1000);
    }
    n.to_string()
}
fn requests(project: &str, from: DateTime<Utc>, to: DateTime<Utc>) -> Scope {
    let mut scope = Scope::new("endpoints_v2", project, from, to);
    scope.and("e.is_stream=0", []);
    scope
}
// Impact of every non-streaming endpoint, as the impact score alert rules read it.
pub(crate) fn impacts(
    app: &App,
    project: &str,
    from: DateTime<Utc>,
    to: DateTime<Utc>,
) -> Result<Vec<(String, usize, f64, String)>> {
    let scope = requests(project, from, to);
    let nearest = |sorted: &[i64], q: f64| sorted[((sorted.len() - 1) as f64 * q) as usize] as f64;
    Ok(Stats::read(&*app.view(None)?, false, &scope, "", nearest)?
        .into_iter()
        .map(|g| {
            let (impact, reason) = g.impact();
            (g.name, g.count as usize, impact, reason)
        })
        .collect())
}
/// Go's FindWorstEndpoints: the ten non-streaming endpoints with the highest impact.
pub fn worst(app: &App, project: &str, from: DateTime<Utc>, to: DateTime<Utc>) -> Result {
    let scope = requests(project, from, to);
    let (groups, _) = Stats::page(&*app.view(None)?, false, &scope, "impact", false, 0, 10)?;
    let rows = groups.into_iter().map(|g| {
        Stats {
            root: false,
            child: false,
            ..g
        }
        .result(false)
    });
    Ok(rows.collect())
}
#[cfg(test)]
mod page_tests {
    use super::*;

    #[test]
    fn counts_read_as_in_go() {
        let read = [7, 999, 1_000, 45_067, 999_999, 1_250_000].map(commas);
        assert_eq!(read, ["7", "999", "1,000", "45,067", "999,999", "1.2M"]);
    }

    #[test]
    fn an_interpolated_percentile_reads_in_whole_nanoseconds() {
        let stats = Stats {
            name: "GET /".into(),
            count: 2,
            p50: 0.,
            p95: 0.,
            p99: 10_500_000_000.4,
            avg: 0.,
            last: String::new(),
            root: true,
            child: false,
            stream: false,
            offset: 0,
            satisfied: 1,
            tolerating: 1,
            client_errors: 0,
            server_errors: 0,
        };
        assert_eq!(stats.impact().1, "P99 latency is 10s");
    }

    #[test]
    fn query_pages_read_like_gos_atoi() {
        let page = |q: &[(&str, &str)]| {
            let query: Query = q
                .iter()
                .map(|(k, v)| (k.to_string(), v.to_string()))
                .collect();
            let p = Page::from_query(&query);
            (p.page, p.page_size, p.go_offset())
        };
        assert_eq!(page(&[]), (1, 25, 0));
        assert_eq!(page(&[("page", "x"), ("pageSize", "-3")]), (1, 25, 0));
        assert_eq!(page(&[("page", "+3"), ("pageSize", "500")]), (3, 100, 200));
        assert_eq!(
            page(&[("page", "9223372036854775808")]).0,
            i64::MAX as usize
        );
    }
}
