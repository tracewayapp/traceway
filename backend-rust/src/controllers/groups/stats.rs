//! The latencies of every endpoint or task, and how much each endpoint needs attention.

use std::collections::HashMap;

use chrono::{DateTime, Utc};
use serde::Serialize;
use serde_json::{Value, json};

use super::{
    QUANTILES, quantile,
    scope::{Kind, Scope, percentile, runs},
    tally,
};
use crate::{
    app::App,
    db::telemetry::{self, params_from_iter},
    error::{Result, internal},
    models::page::Page,
    time::{date, display_date},
};

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Order {
    Count,
    LastSeen,
    P50,
    P95,
    P99,
    Average,
    Impact,
}

impl Order {
    /// The order a request names, or the one that puts first what needs attention.
    pub fn named(name: &str, kind: Kind) -> Self {
        match name {
            "count" => Self::Count,
            "last_seen" => Self::LastSeen,
            "p50_duration" => Self::P50,
            "p95_duration" => Self::P95,
            "p99_duration" if kind == Kind::Endpoint => Self::P99,
            "avg_duration" => Self::Average,
            _ => Self::Impact,
        }
    }

    fn column(self, kind: Kind) -> &'static str {
        match self {
            Self::Count => "total",
            Self::LastSeen => "seen",
            Self::P50 => "p50",
            Self::P95 => "p95",
            Self::P99 => "p99",
            Self::Average => "mean",
            Self::Impact if kind == Kind::Task => "total*(p95-p50)",
            Self::Impact => "impact",
        }
    }
}

#[derive(Clone, Copy)]
pub struct Sort {
    pub order: Order,
    pub ascending: bool,
}

/// How much an endpoint needs attention, from 0 to 1, and what is wrong with it.
#[derive(Debug)]
pub struct Impact {
    pub score: f64,
    pub reason: String,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct EndpointGroup {
    endpoint: String,
    count: i64,
    p50_duration: i64,
    p95_duration: i64,
    p99_duration: i64,
    avg_duration: i64,
    last_seen: String,
    impact: f64,
    impact_reason: String,
    is_stream: bool,
    has_root: bool,
    has_non_root: bool,
}

#[derive(Default)]
pub struct Stats {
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
    /// How much slower than others the endpoint may be, in nanoseconds.
    offset: i64,
    satisfied: i64,
    tolerating: i64,
    client_errors: i64,
    server_errors: i64,
}

/// The score `Stats::impact` computes, for ClickHouse to order and page by.
const IMPACT: &str = "greatest(if(stream=1,0,1-(satisfied+tolerating*0.5)/total),multiIf(rate>0.33,0.75,rate>0.2,0.5,rate>0.1,0.25,0),\
if(stream=1,0,multiIf(p99-slow*1e6>8e9,0.75,p99-slow*1e6>6e9,0.5,p99-slow*1e6>3e9,0.25,0)),\
if(name!='UNMATCHED' AND total>10,multiIf(client/total>0.5,0.75,client/total>0.25,0.5,0),0),\
multiIf((rate>0.1 AND bad>=500) OR (rate>0.05 AND bad>=2000) OR (rate>0.01 AND bad>=10000),0.75,\
(rate>0.1 AND bad>=50) OR (rate>0.05 AND bad>=500) OR (rate>0.01 AND bad>=2000),0.5,\
(rate>0.05 AND bad>=50) OR (rate>0.01 AND bad>=500),0.25,0))";

impl Stats {
    /// One page of the groups of `scope`, and how many there are.
    pub fn page(
        db: &telemetry::Connection,
        kind: Kind,
        scope: &Scope,
        sort: Sort,
        page: Page,
    ) -> Result<(Vec<Self>, usize)> {
        if cfg!(feature = "pgch") {
            let rows = Self::read(db, kind, scope, Some((sort, page)), percentile)?;
            let count = scope.count(db, &format!("uniq({})", kind.column()))?;
            return Ok((rows, count));
        }
        let mut ranked: Vec<_> = Self::read(db, kind, scope, None, percentile)?
            .into_iter()
            .map(|group| (group.key(sort.order, kind), group))
            .collect();
        ranked.sort_by(|(a, _), (b, _)| {
            if sort.ascending {
                a.total_cmp(b)
            } else {
                b.total_cmp(a)
            }
        });
        let count = ranked.len();
        let rows = ranked
            .into_iter()
            .skip(page.offset())
            .take(page.size())
            .map(|(_, group)| group)
            .collect();
        Ok((rows, count))
    }

    /// Every group of `scope`, or the page of them that ClickHouse is asked for.
    fn read(
        db: &telemetry::Connection,
        kind: Kind,
        scope: &Scope,
        page: Option<(Sort, Page)>,
        quantile_of: fn(&[i64], f64) -> f64,
    ) -> Result<Vec<Self>> {
        let name = kind.column();
        let (status, slow) = match kind {
            Kind::Task => ("0", "0"),
            Kind::Endpoint => ("e.status_code", "coalesce(s.offset_ms,0)"),
        };
        let good = format!("750000000+{slow}*1000000");
        let fair = format!("1500000000+{slow}*1000000");
        let [p50, p95, p99] = [0.5, 0.95, 0.99].map(|q| quantile("e.duration", q));
        let with_offsets = |table: &str| {
            let join = format!(
                " e LEFT JOIN {table} s ON e.project_id=s.project_id AND e.endpoint=s.endpoint WHERE"
            );
            scope.from.replacen(" e WHERE", &join, 1)
        };
        let (from, groups, stream) = match kind {
            Kind::Task => (scope.from.clone(), "e.task_name", "0"),
            Kind::Endpoint if cfg!(feature = "pgch") => (
                with_offsets("(SELECT * FROM slow_endpoints FINAL)"),
                "e.endpoint,s.offset_ms,e.is_stream",
                "e.is_stream",
            ),
            Kind::Endpoint => (
                with_offsets("slow_endpoints"),
                "e.endpoint,s.offset_ms",
                "max(e.is_stream)",
            ),
        };
        let mut impact = String::new();
        let mut tail = String::new();
        if let Some((sort, page)) = page {
            let column = sort.order.column(kind);
            if column == "impact" {
                impact = format!(
                    ",if(stream=1,server,total-satisfied-tolerating) AS bad,bad/total AS rate,{IMPACT} AS impact"
                );
            }
            let direction = if sort.ascending { "ASC" } else { "DESC" };
            tail = format!(
                "ORDER BY {column} {direction} LIMIT {} OFFSET {}",
                page.size(),
                page.offset()
            );
        }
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
            .query_map(params_from_iter(scope.args.iter()), Self::from_row)?
            .collect::<telemetry::Result<Vec<_>>>()?;
        if !QUANTILES {
            let mut latencies = HashMap::new();
            let sql = format!("SELECT 0,{name},e.duration {}", scope.from);
            runs(db, &sql, &scope.args, |_, name, sorted| {
                latencies.insert(name, [0.5, 0.95, 0.99].map(|q| quantile_of(sorted, q)));
            })?;
            for group in &mut groups {
                [group.p50, group.p95, group.p99] =
                    latencies.remove(&group.name).unwrap_or_default();
            }
        }
        for group in groups.iter_mut().filter(|group| group.stream) {
            (group.p50, group.p95, group.p99, group.avg) = (0., 0., 0., 0.);
        }
        Ok(groups)
    }

    fn from_row(row: &telemetry::Row) -> telemetry::Result<Self> {
        let latency = |column| {
            row.get::<_, Option<f64>>(column)
                .map(Option::unwrap_or_default)
        };
        Ok(Self {
            name: row.get(0)?,
            count: row.get(1)?,
            p50: latency(2)?,
            p95: latency(3)?,
            p99: latency(4)?,
            avg: latency(5)?,
            last: display_date(row.get(6)?),
            root: row.get(7)?,
            child: row.get(8)?,
            stream: row.get(9)?,
            offset: row.get::<_, i64>(10)? * 1_000_000,
            satisfied: row.get(11)?,
            tolerating: row.get(12)?,
            client_errors: row.get(13)?,
            server_errors: row.get(14)?,
        })
    }

    fn key(&self, order: Order, kind: Kind) -> f64 {
        match order {
            Order::Count => self.count as f64,
            Order::LastSeen => date(&self.last).map_or(0., |at| at.timestamp_micros() as f64),
            Order::P50 => self.p50,
            Order::P95 => self.p95,
            Order::P99 => self.p99,
            Order::Average => self.avg,
            Order::Impact if kind == Kind::Task => self.count as f64 * (self.p95 - self.p50),
            Order::Impact => self.impact().score,
        }
    }

    /// The worst of what is wrong with an endpoint.
    fn impact(&self) -> Impact {
        let total = self.count as f64;
        let bad = if self.stream {
            self.server_errors
        } else {
            self.count - self.satisfied - self.tolerating
        };
        let rate = bad as f64 / total;
        let client = self.client_errors as f64 / total;
        let dissatisfied = if self.stream {
            0.
        } else {
            1. - (self.satisfied as f64 + self.tolerating as f64 * 0.5) / total
        };
        let failing = graded(rate, [0.33, 0.2, 0.1]);
        let rejecting = if self.name == "UNMATCHED" || self.count <= 10 {
            0.
        } else {
            graded(client, [0.5, 0.25, f64::INFINITY])
        };
        let slow = graded((self.p99 - self.offset as f64) / 1e9, [8., 6., 3.]);
        let volume = volume(rate, bad);
        let score = [failing, rejecting, slow, volume]
            .into_iter()
            .fold(dissatisfied, f64::max);

        let reason = if score < 0.25 {
            if self.stream {
                "Streaming endpoint is healthy".into()
            } else {
                "Endpoint is healthy".into()
            }
        } else if slow == score {
            let seconds = self.p99.trunc() / 1e9;
            let decimals = usize::from(seconds < 10.);
            format!("P99 latency is {seconds:.decimals$}s")
        } else if volume == score {
            let (bad, percent) = (short_count(bad), rate * 100.);
            if self.stream {
                format!("{bad} server errors with {percent:.1}% error rate")
            } else {
                format!("{bad} slow or failing requests ({percent:.1}%)")
            }
        } else if rejecting == score {
            let stream = if self.stream { "stream " } else { "" };
            format!(
                "{:.0}% of {stream}requests returning 4xx errors",
                client * 100.
            )
        } else if self.stream {
            format!(
                "{:.0}% of stream requests returning 5xx errors",
                rate * 100.
            )
        } else {
            let share = if failing == score {
                rate
            } else {
                1. - self.satisfied as f64 / total
            };
            format!("{:.0}% of requests are slow or failing", share * 100.)
        };
        Impact { score, reason }
    }

    pub fn into_json(self, kind: Kind) -> Result {
        let [p50, p95, p99, avg] = [self.p50, self.p95, self.p99, self.avg].map(|v| v as i64);
        if kind == Kind::Task {
            return Ok(json!({
                "taskName": self.name,
                "count": self.count,
                "p50Duration": p50,
                "p95Duration": p95,
                "avgDuration": avg,
                "lastSeen": self.last,
                "hasRoot": self.root,
                "hasNonRoot": self.child,
            }));
        }
        let Impact { score, reason } = self.impact();
        serde_json::to_value(EndpointGroup {
            endpoint: self.name,
            count: self.count,
            p50_duration: p50,
            p95_duration: p95,
            p99_duration: p99,
            avg_duration: avg,
            last_seen: self.last,
            impact: score,
            impact_reason: reason,
            is_stream: self.stream,
            has_root: self.root,
            has_non_root: self.child,
        })
        .map_err(internal)
    }
}

/// 0.75, 0.5 or 0.25 for a value above the first, second or third limit.
fn graded(value: f64, limits: [f64; 3]) -> f64 {
    let grade = limits.iter().zip([0.75, 0.5, 0.25]);
    grade
        .filter(|(limit, _)| value > **limit)
        .map(|(_, grade)| grade)
        .next()
        .unwrap_or_default()
}

/// Many failures matter at a rate that a few would not.
fn volume(rate: f64, bad: i64) -> f64 {
    let any = |limits: &[(f64, i64)]| limits.iter().any(|(r, n)| rate > *r && bad >= *n);
    if any(&[(0.1, 500), (0.05, 2000), (0.01, 10_000)]) {
        0.75
    } else if any(&[(0.1, 50), (0.05, 500), (0.01, 2000)]) {
        0.5
    } else if any(&[(0.05, 50), (0.01, 500)]) {
        0.25
    } else {
        0.
    }
}

fn short_count(count: i64) -> String {
    match count {
        1_000_000.. => format!("{:.1}M", count as f64 / 1e6),
        1000.. => format!("{},{:03}", count / 1000, count % 1000),
        _ => count.to_string(),
    }
}

/// The requests of a project that end when they are answered.
fn requests(project: &str, from: DateTime<Utc>, to: DateTime<Utc>) -> Scope {
    let mut scope = Scope::new(Kind::Endpoint.table(), project, from, to);
    scope.and("e.is_stream=0", []);
    scope
}

/// Every endpoint's name, request count, impact score and its reason, for alert rules.
pub fn impacts(
    app: &App,
    project: &str,
    from: DateTime<Utc>,
    to: DateTime<Utc>,
) -> Result<Vec<(String, usize, f64, String)>> {
    let nearest = |sorted: &[i64], q: f64| sorted[((sorted.len() - 1) as f64 * q) as usize] as f64;
    let scope = requests(project, from, to);
    let groups = Stats::read(&*app.view(None)?, Kind::Endpoint, &scope, None, nearest)?;
    Ok(groups
        .into_iter()
        .map(|group| {
            let Impact { score, reason } = group.impact();
            (group.name, group.count as usize, score, reason)
        })
        .collect())
}

/// The ten endpoints with the highest impact.
pub fn worst(
    app: &App,
    project: &str,
    from: DateTime<Utc>,
    to: DateTime<Utc>,
) -> Result<Vec<Value>> {
    let sort = Sort {
        order: Order::Impact,
        ascending: false,
    };
    let scope = requests(project, from, to);
    let first = Page::new(1, 10);
    let (groups, _) = Stats::page(&*app.view(None)?, Kind::Endpoint, &scope, sort, first)?;
    let rows = groups
        .into_iter()
        .map(|group| group.into_json(Kind::Endpoint));
    rows.collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_count_is_short_enough_for_a_sentence() {
        let short = [7, 999, 1_000, 45_067, 999_999, 1_250_000].map(short_count);
        assert_eq!(short, ["7", "999", "1,000", "45,067", "999,999", "1.2M"]);
    }

    #[test]
    fn the_worst_problem_is_the_reason() {
        let reason = |stats: Stats| {
            let Impact { score, reason } = stats.impact();
            (score, reason)
        };
        let healthy = || Stats {
            name: "GET /".into(),
            count: 100,
            satisfied: 100,
            ..Default::default()
        };
        assert_eq!(reason(healthy()), (0., "Endpoint is healthy".into()));
        let slow = Stats {
            p99: 10_500_000_000.4,
            ..healthy()
        };
        assert_eq!(reason(slow), (0.75, "P99 latency is 10s".into()));
        let allowed = Stats {
            p99: 10_500_000_000.4,
            offset: 10_000_000_000,
            ..healthy()
        };
        assert_eq!(reason(allowed).0, 0.);
        let rejecting = Stats {
            client_errors: 30,
            ..healthy()
        };
        let expected = "30% of requests returning 4xx errors";
        assert_eq!(reason(rejecting), (0.5, expected.into()));
        let failing = Stats {
            satisfied: 75,
            server_errors: 25,
            ..healthy()
        };
        let expected = "25% of requests are slow or failing";
        assert_eq!(reason(failing), (0.5, expected.into()));
        let many = Stats {
            count: 10_000,
            satisfied: 8_800,
            ..healthy()
        };
        let expected = "1,200 slow or failing requests (12.0%)";
        assert_eq!(reason(many), (0.75, expected.into()));
    }
}
