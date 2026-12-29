//! Endpoints and tasks as the lists show them: their latencies, and how much each endpoint needs
//! attention.

use serde::Serialize;

use super::run::Kind;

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

/// A group as answers have it.
#[derive(Serialize)]
#[serde(untagged)]
pub enum Shown {
    Task(TaskGroup),
    Endpoint(EndpointGroup),
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct TaskGroup {
    task_name: String,
    count: i64,
    p50_duration: i64,
    p95_duration: i64,
    avg_duration: i64,
    last_seen: String,
    has_root: bool,
    has_non_root: bool,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct EndpointGroup {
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
pub struct Group {
    pub name: String,
    pub count: i64,
    pub p50: f64,
    pub p95: f64,
    pub p99: f64,
    pub avg: f64,
    pub last: String,
    pub root: bool,
    pub child: bool,
    pub stream: bool,
    /// How much slower than others the endpoint may be, in nanoseconds.
    pub offset: i64,
    pub satisfied: i64,
    pub tolerating: i64,
    pub client_errors: i64,
    pub server_errors: i64,
}

impl Group {
    /// The worst of what is wrong with an endpoint.
    pub fn impact(&self) -> Impact {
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

    pub fn shown(self, kind: Kind) -> Shown {
        let [p50, p95, p99, avg] = [self.p50, self.p95, self.p99, self.avg].map(|v| v as i64);
        if kind == Kind::Task {
            return Shown::Task(TaskGroup {
                task_name: self.name,
                count: self.count,
                p50_duration: p50,
                p95_duration: p95,
                avg_duration: avg,
                last_seen: self.last,
                has_root: self.root,
                has_non_root: self.child,
            });
        }
        let Impact { score, reason } = self.impact();
        Shown::Endpoint(EndpointGroup {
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
        let reason = |stats: Group| {
            let Impact { score, reason } = stats.impact();
            (score, reason)
        };
        let healthy = || Group {
            name: "GET /".into(),
            count: 100,
            satisfied: 100,
            ..Default::default()
        };
        assert_eq!(reason(healthy()), (0., "Endpoint is healthy".into()));
        let slow = Group {
            p99: 10_500_000_000.4,
            ..healthy()
        };
        assert_eq!(reason(slow), (0.75, "P99 latency is 10s".into()));
        let allowed = Group {
            p99: 10_500_000_000.4,
            offset: 10_000_000_000,
            ..healthy()
        };
        assert_eq!(reason(allowed).0, 0.);
        let rejecting = Group {
            client_errors: 30,
            ..healthy()
        };
        let expected = "30% of requests returning 4xx errors";
        assert_eq!(reason(rejecting), (0.5, expected.into()));
        let failing = Group {
            satisfied: 75,
            server_errors: 25,
            ..healthy()
        };
        let expected = "25% of requests are slow or failing";
        assert_eq!(reason(failing), (0.5, expected.into()));
        let many = Group {
            count: 10_000,
            satisfied: 8_800,
            ..healthy()
        };
        let expected = "1,200 slow or failing requests (12.0%)";
        assert_eq!(reason(many), (0.75, expected.into()));
    }
}
