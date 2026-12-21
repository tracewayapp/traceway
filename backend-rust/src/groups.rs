use super::*;
use gobind::Go;
use std::collections::BTreeMap;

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
#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct RequestBody {
    from_date: String,
    to_date: String,
    search: String,
    root_filter: String,
    method_filter: String,
    order_by: String,
    sort_direction: String,
    pagination: Page,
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
#[derive(Default)]
struct Stats {
    last: String,
    root: bool,
    child: bool,
    stream: bool,
    offset: i64,
    durations: Vec<i64>,
    server_errors: u64,
    client_errors: u64,
    satisfied: u64,
    tolerating: u64,
}
impl Stats {
    fn percentile(&self, q: f64) -> i64 {
        if self.stream {
            return 0;
        }
        let pos = (self.durations.len() - 1) as f64 * q;
        let low = self.durations[pos.floor() as usize];
        let high = self.durations[pos.ceil() as usize];
        (low as f64 + (high - low) as f64 * pos.fract()) as i64
    }
    fn impact(&self, name: &str, p99: i64) -> (f64, String) {
        let n = self.durations.len() as u64;
        let total = n as f64;
        let bad = if self.stream {
            self.server_errors
        } else {
            n - self.satisfied - self.tolerating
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
        let client_score: f64 = if name == "UNMATCHED" || n <= 10 {
            0.0
        } else if client > 0.5 {
            0.75
        } else if client > 0.25 {
            0.5
        } else {
            0.0
        };
        let latency = (p99 - self.offset) as f64 / 1e9;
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
        let reason = if score < 0.25 {
            if self.stream {
                "Streaming endpoint is healthy".into()
            } else {
                "Endpoint is healthy".into()
            }
        } else if slow == score {
            let secs = p99 as f64 / 1e9;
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
    fn result(mut self, name: String, task: bool) -> Value {
        self.durations.sort_unstable();
        let count = self.durations.len();
        let avg = if self.stream {
            0
        } else {
            (self.durations.iter().map(|&v| v as f64).sum::<f64>() / count as f64) as i64
        };
        let last = display_date(self.last.clone());
        let (p50, p95) = (self.percentile(0.5), self.percentile(0.95));
        if task {
            return json!({"taskName":name,"count":count,"p50Duration":p50,"p95Duration":p95,"avgDuration":avg,
                "lastSeen":last,"hasRoot":self.root,"hasNonRoot":self.child});
        }
        let p99 = self.percentile(0.99);
        let (impact, reason) = self.impact(&name, p99);
        json!({"endpoint":name,"count":count,"p50Duration":p50,"p95Duration":p95,"p99Duration":p99,"avgDuration":avg,
            "lastSeen":last,"impact":impact,"impactReason":reason,"isStream":self.stream,"hasRoot":self.root,"hasNonRoot":self.child})
    }
}
// Impact of every non-streaming endpoint, as the impact score alert rules read it.
pub(crate) fn impacts(
    app: &App,
    project: &str,
    from: DateTime<Utc>,
    to: DateTime<Utc>,
) -> Result<Vec<(String, usize, f64, String)>> {
    let mut groups = BTreeMap::<String, Stats>::new();
    let db = app.store()?;
    let mut stmt = db.prepare("SELECT e.endpoint,e.duration,e.status_code,coalesce(s.offset_ms,0) FROM endpoints_v2 e LEFT JOIN slow_endpoints s ON e.project_id=s.project_id AND e.endpoint=s.endpoint WHERE e.project_id=? AND e.recorded_at BETWEEN ? AND ? AND e.is_stream=false")?;
    let mut rows = stmt.query(telemetry::params![project, stamp(from), stamp(to)])?;
    while let Some(r) = rows.next()? {
        let g = groups.entry(r.get(0)?).or_default();
        let duration: i64 = r.get(1)?;
        let status: i64 = r.get(2)?;
        g.offset = r.get::<_, i64>(3)? * 1_000_000;
        g.client_errors += u64::from((400..500).contains(&status));
        if status < 500 {
            if duration <= 750_000_000 + g.offset {
                g.satisfied += 1
            } else if duration <= 1_500_000_000 + g.offset {
                g.tolerating += 1
            }
        }
        g.durations.push(duration);
    }
    Ok(groups
        .into_iter()
        .map(|(name, mut g)| {
            g.durations.sort_unstable();
            // DuckDB and ClickHouse interpolate a percentile; Go takes one of the values on SQLite.
            let p99 = if cfg!(any(feature = "duckdb", feature = "pgch")) {
                g.percentile(0.99)
            } else {
                g.durations[((g.durations.len() - 1) as f64 * 0.99) as usize]
            };
            let (impact, reason) = g.impact(&name, p99);
            (name, g.durations.len(), impact, reason)
        })
        .collect())
}
pub fn list(app: &App, c: &Call, id: &str) -> Result {
    grouped(app, c.path.starts_with("tasks"), &c.body, id, true)
}
pub fn grouped(app: &App, task: bool, body: &[u8], id: &str, traced: bool) -> Result {
    let (name, fields) = if task {
        ("TaskSearchRequest", &SEARCH[..7])
    } else {
        ("EndpointSearchRequest", SEARCH)
    };
    let mut q: RequestBody = gobind::read(body, name, fields)?;
    if !task {
        q.method_filter = details::method(&q.method_filter)?
    }
    let offset = q.pagination.offset()?;

    let source = if task {
        "SELECT task_name,duration,recorded_at,is_root,0,0,0 FROM tasks_v2 e"
    } else {
        "SELECT e.endpoint,e.duration,e.recorded_at,e.is_root,e.status_code,e.is_stream,coalesce(s.offset_ms,0) FROM endpoints_v2 e LEFT JOIN slow_endpoints s ON e.project_id=s.project_id AND e.endpoint=s.endpoint"
    };
    let mut groups = BTreeMap::<String, Stats>::new();
    let db = app.store()?;
    let _failing = traced.then(|| {
        monitoring::error_context(if task {
            "error loading stats by name"
        } else {
            "error loading stats"
        })
    });
    let loading = traced.then(|| {
        monitoring::span(if task {
            "loading grouped tasks"
        } else {
            "loading grouped endpoints"
        })
    });
    let mut stmt = db.prepare(&format!(
        "{source} WHERE e.project_id=? AND e.recorded_at BETWEEN ? AND ? ORDER BY e.recorded_at"
    ))?;
    let mut rows = stmt.query(telemetry::params![
        id,
        stamp(date(&q.from_date)?),
        stamp(date(&q.to_date)?)
    ])?;
    let search = q.search.to_lowercase();
    while let Some(r) = rows.next()? {
        let name: String = r.get(0)?;
        if !name.to_lowercase().contains(&search)
            || (!task
                && !q.method_filter.is_empty()
                && !name
                    .to_ascii_uppercase()
                    .starts_with(&format!("{} ", q.method_filter.to_ascii_uppercase())))
        {
            continue;
        }
        let root: bool = r.get(3)?;
        if (q.root_filter == "root" && !root) || (q.root_filter == "non_root" && root) {
            continue;
        }
        let g = groups.entry(name).or_default();
        let duration: i64 = r.get(1)?;
        g.last = r.get(2)?;
        g.root |= root;
        g.child |= !root;
        g.stream |= r.get::<_, bool>(5)?;
        g.offset = r.get::<_, i64>(6)? * 1_000_000;
        let status: i64 = r.get(4)?;
        g.server_errors += u64::from(status >= 500);
        g.client_errors += u64::from((400..500).contains(&status));
        if status < 500 {
            if duration <= 750_000_000 + g.offset {
                g.satisfied += 1
            } else if duration <= 1_500_000_000 + g.offset {
                g.tolerating += 1
            }
        }
        g.durations.push(duration);
    }
    drop(rows);
    drop(stmt);
    drop(loading);
    let mut data = groups
        .into_iter()
        .map(|(name, g)| g.result(name, task))
        .collect::<Vec<_>>();
    let key = match q.order_by.as_str() {
        "count" => "count",
        "p95" => "p95Duration",
        "p50" => "p50Duration",
        "lastSeen" => "lastSeen",
        _ if task => "count",
        _ => "impact",
    };
    data.sort_by(|a, b| {
        let order = if key == "lastSeen" {
            a[key].as_str().cmp(&b[key].as_str())
        } else {
            a[key]
                .as_f64()
                .partial_cmp(&b[key].as_f64())
                .unwrap_or(std::cmp::Ordering::Equal)
        };
        if q.sort_direction == "asc" {
            order
        } else {
            order.reverse()
        }
    });
    let count = data.len();
    // Go returns a nil slice (JSON null) where its repository appended nothing: no groups at all, and for
    // tasks also a page past the end (SQL-paged orders) or past the length (orders sorted in Go).
    let sorted_in_go = matches!(
        q.order_by.as_str(),
        "p50_duration" | "p95_duration" | "impact"
    );
    let null = count == 0 || (task && (offset > count || (offset == count && !sorted_in_go)));
    let items = data
        .into_iter()
        .skip(offset)
        .take(q.pagination.page_size)
        .collect::<Vec<_>>();
    let items = if null { Value::Null } else { json!(items) };
    Ok(json!({"data":items,"pagination":q.pagination.response(count)}))
}

#[cfg(test)]
mod page_tests {
    use super::*;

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
