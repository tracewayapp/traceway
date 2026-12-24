//! Which rollup of the stored samples a query reads.

use std::time::Duration;

use chrono::Utc;
use promql_parser::parser::Expr;

use super::times;
use crate::{
    error::Result,
    query::{Window, tree::children, units::duration_text},
};

const MINUTE: i64 = 60_000;
const HOUR: i64 = 60 * MINUTE;
const DAY: i64 = 24 * HOUR;

/// The step of a subquery that names none.
pub const SUBQUERY_STEP: Duration = Duration::from_secs(60);

/// What a query needs of the samples it reads.
#[derive(Default)]
struct Needs {
    /// The shortest range it selects.
    width: Option<i64>,
    /// The shortest time between two evaluations.
    step: Option<i64>,
    /// Whether it counts or compares single samples.
    exact: bool,
}

impl Needs {
    /// `function` is the one directly around the expression, if any.
    fn visit(&mut self, expr: &Expr, function: &str) {
        let inside = match expr {
            Expr::Paren(_) => function,
            Expr::Call(call) => call.func.name,
            Expr::Extension(_) => {
                self.exact = true;
                ""
            }
            Expr::MatrixSelector(matrix) => {
                let width = matrix.range.as_millis() as i64;
                self.width = Some(self.width.map_or(width, |least| least.min(width)));
                self.exact |= reads_each_sample(function);
                ""
            }
            Expr::Subquery(subquery) => {
                let step = subquery.step.unwrap_or(SUBQUERY_STEP).as_millis() as i64;
                self.step = Some(self.step.map_or(step, |least| least.min(step)));
                ""
            }
            _ => "",
        };
        for child in children(expr) {
            self.visit(child, inside);
        }
    }
}

fn reads_each_sample(function: &str) -> bool {
    matches!(
        function,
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
    )
}

/// The finest step at least as long as `step` at which samples from `start` on are still kept.
/// 0 stands for the samples as they were sent.
fn retained(start: i64, step: i64) -> i64 {
    if !cfg!(feature = "pgch") {
        return step;
    }
    let age = Utc::now().timestamp_millis().saturating_sub(start);
    // A day less than they are kept for, since expired rows are not removed at once.
    let kept = match age / DAY {
        ..6 => 0,
        6..29 => MINUTE,
        29..364 => HOUR,
        _ => DAY,
    };
    step.max(kept)
}

fn text(step: i64) -> String {
    duration_text(step * 1_000_000)
}

/// The step in milliseconds of the samples to read, and a warning when it is wider than the query
/// needs. Makes the lookback of the window long enough for it.
pub fn resolution(expr: &Expr, window: &mut Window) -> Result<(i64, Option<String>)> {
    let mut needs = Needs {
        step: (!window.instant).then_some(window.step),
        ..Needs::default()
    };
    needs.visit(expr, "");
    // How many samples a range needs at least. One evaluation can afford to read more.
    let samples = if window.instant { 60 } else { 4 };
    let fits = |step: &i64| {
        needs.step.is_none_or(|most| most >= *step)
            && needs.width.is_none_or(|width| width >= samples * step)
    };
    let wanted = if needs.exact || needs.width.is_none() && needs.step.is_none() {
        0
    } else {
        [DAY, HOUR, MINUTE].into_iter().find(fits).unwrap_or(0)
    };
    window.lookback = window.lookback.max(2 * wanted);
    let Some((from, _)) = times::read(expr, window)? else {
        return Ok((0, None));
    };
    let step = retained(from, wanted);
    window.lookback = window.lookback.max(2 * step);
    let warning = (step > wanted).then(|| {
        let mut warning = format!(
            "Samples this old are only kept at {} resolution.",
            text(step)
        );
        if needs.width.is_some_and(|width| width < 2 * step) {
            warning += &format!(
                " Range selectors shorter than {} find too few samples; widen them.",
                text(2 * step)
            );
        }
        warning
    });
    Ok((step, warning))
}

pub fn table(step: i64) -> &'static str {
    match step {
        MINUTE => "metric_points_1m",
        HOUR => "metric_points_1h",
        DAY => "metric_points_1d",
        _ => "metric_points",
    }
}

/// The smallest table that knows every series with samples from `start` on, and the start of the
/// first of its buckets.
pub fn discovery(start: i64) -> (&'static str, i64) {
    if cfg!(feature = "pgch") {
        let step = retained(start, MINUTE);
        (table(step), start.div_euclid(step) * step)
    } else {
        ("metric_points", start)
    }
}
