use super::*;

const MINUTE: i64 = 60_000;
const HOUR: i64 = 60 * MINUTE;
const DAY: i64 = 24 * HOUR;

#[derive(Default)]
struct Limits {
    width: Option<i64>,
    step: Option<i64>,
    exact: bool,
}
impl Limits {
    fn visit(&mut self, e: &Expr, parent: &str) {
        match e {
            Expr::Extension(_) => self.exact = true,
            Expr::Call(f) => {
                for a in &f.args.args {
                    self.visit(a, f.func.name);
                }
            }
            Expr::MatrixSelector(m) => {
                let range = m.range.as_millis() as i64;
                self.width = Some(self.width.map_or(range, |v| v.min(range)));
                self.exact |= matches!(
                    parent,
                    "count_over_time"
                        | "sum_over_time"
                        | "changes"
                        | "resets"
                        | "quantile_over_time"
                        | "stddev_over_time"
                        | "stdvar_over_time"
                        | "mad_over_time"
                        | "present_over_time"
                        | "absent_over_time"
                );
            }
            Expr::Subquery(s) => {
                let step = s.step.unwrap_or(Duration::from_secs(60)).as_millis() as i64;
                self.step = Some(self.step.map_or(step, |v| v.min(step)));
                self.visit(&s.expr, "");
            }
            Expr::Aggregate(a) => {
                self.visit(&a.expr, "");
                if let Some(p) = &a.param {
                    self.visit(p, "")
                }
            }
            Expr::Binary(b) => {
                self.visit(&b.lhs, "");
                self.visit(&b.rhs, "");
            }
            Expr::Unary(u) => self.visit(&u.expr, ""),
            Expr::Paren(p) => self.visit(&p.expr, parent),
            _ => {}
        }
    }
}

fn retained(start: i64, want: i64) -> i64 {
    if !cfg!(feature = "pgch") {
        return want;
    }
    let age = Utc::now().timestamp_millis().saturating_sub(start);
    // Keep a day of margin since TTL merges do not run at the query boundary.
    want.max(if age < 6 * DAY {
        0
    } else if age < 29 * DAY {
        MINUTE
    } else if age < 364 * DAY {
        HOUR
    } else {
        DAY
    })
}
fn duration_label(ms: i64) -> String {
    if ms >= HOUR {
        format!("{}h0m0s", ms / HOUR)
    } else {
        format!("{}m0s", ms / MINUTE)
    }
}
pub(super) fn resolution(e: &Expr, w: &mut Window) -> Result<(i64, Option<String>)> {
    let mut limits = Limits {
        step: (!w.instant).then_some(w.step),
        ..Default::default()
    };
    limits.visit(e, "");
    let samples = if w.instant { 60 } else { 4 };
    let want = if limits.exact || (limits.width.is_none() && limits.step.is_none()) {
        0
    } else {
        [DAY, HOUR, MINUTE]
            .into_iter()
            .find(|&d| {
                limits.step.is_none_or(|s| s >= d) && limits.width.is_none_or(|r| r >= samples * d)
            })
            .unwrap_or(0)
    };
    w.lookback = w.lookback.max(2 * want);
    let mut bounds = None;
    plan(e, w, (w.start, w.end), &mut bounds)?;
    let Some((from, _)) = bounds else {
        return Ok((0, None));
    };
    let got = retained(from, want);
    w.lookback = w.lookback.max(2 * got);
    let note = (got > want).then(|| {
        let mut msg = format!(
            "Samples this old are only kept at {} resolution.",
            duration_label(got)
        );
        if limits.width.is_some_and(|r| r < 2 * got) {
            msg += &format!(
                " Range selectors shorter than {} find too few samples; widen them.",
                duration_label(2 * got)
            );
        }
        msg
    });
    Ok((got, note))
}

pub(super) fn table(step: i64) -> &'static str {
    match step {
        MINUTE => "metric_points_1m",
        HOUR => "metric_points_1h",
        DAY => "metric_points_1d",
        _ => "metric_points",
    }
}

pub(super) fn discovery(start: i64) -> (&'static str, i64) {
    if cfg!(feature = "pgch") {
        let step = retained(start, MINUTE);
        (table(step), start.div_euclid(step) * step)
    } else {
        ("metric_points", start)
    }
}
