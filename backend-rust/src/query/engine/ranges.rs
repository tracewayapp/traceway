//! Range vectors: the samples of a range of time for each series.

use promql_parser::parser::{Expr, SubqueryExpr};

use super::{
    eval::{Eval, Span},
    growth::Growth,
    histogram::{self, Histograms},
    rollup::SUBQUERY_STEP,
    times,
};
use crate::{
    error::{Result, invalid, validation},
    query::{
        Series,
        promql::{Extended, extended},
    },
};

const MAX_SUBQUERY_STEPS: i64 = 10_000_000;

pub struct Ranges {
    pub series: Series,
    pub histograms: Histograms,
    pub end: i64,
    pub width: i64,
}

impl Eval<'_> {
    pub fn ranges(&mut self, expr: &Expr, time: i64) -> Result<Ranges> {
        match expr {
            Expr::Paren(paren) => self.ranges(&paren.expr, time),
            Expr::MatrixSelector(matrix) => {
                let width = times::milliseconds(matrix.range)?;
                let end = times::of_selector(&matrix.vs, self.window, time)?;
                let last = false;
                let (series, histograms) = self.select(&matrix.vs, Span { end, width, last })?;
                Ok(Ranges {
                    series,
                    histograms,
                    end,
                    width,
                })
            }
            Expr::Subquery(subquery) => self.subquery(subquery, time),
            _ => {
                let extended = extended(expr);
                self.extended(
                    extended.ok_or_else(|| validation("expected range vector"))?,
                    time,
                )
            }
        }
    }

    fn subquery(&mut self, subquery: &SubqueryExpr, time: i64) -> Result<Ranges> {
        let end = times::modified(&subquery.at, &subquery.offset, self.window, time)?;
        let width = times::milliseconds(subquery.range)?;
        let step = subquery.step.unwrap_or(SUBQUERY_STEP).as_millis() as i64;
        if step < 1 || width / step > MAX_SUBQUERY_STEPS {
            return Err(validation("too many query samples"));
        }
        // It is evaluated at multiples of the step, whatever time it is asked for.
        let before = (end - width).div_euclid(step);
        let start = before.checked_add(1).and_then(|n| n.checked_mul(step));
        let mut ranges = Ranges {
            series: Series::new(),
            histograms: Histograms::new(),
            end,
            width,
        };
        for at in (start.ok_or_else(invalid)?..=end).step_by(step as usize) {
            let found = self.at(&subquery.expr, at)?;
            self.spend((found.numbers.len() + found.histograms.len()).max(1))?;
            for (labels, number) in found.numbers {
                ranges.series.entry(labels).or_default().push((at, number));
            }
            for (labels, histogram) in found.histograms {
                let points = ranges.histograms.entry(labels).or_default();
                points.push((at, histogram));
            }
        }
        Ok(ranges)
    }

    fn extended(&mut self, extended: &Extended, time: i64) -> Result<Ranges> {
        let function = self.function;
        let smooth = extended.smooth;
        let supported = matches!(function, "" | "rate" | "increase" | "delta")
            || !smooth && matches!(function, "changes" | "resets");
        if !supported {
            let modifier = if smooth {
                "smoothed modifier can only be used with: delta, increase, rate"
            } else {
                "anchored modifier can only be used with: changes, delta, increase, rate, resets"
            };
            return Err(validation(&format!("{modifier} - not with {function}")));
        }
        let selector = &extended.selector.vs;
        let width = times::milliseconds(extended.selector.range)?;
        let end = times::of_selector(selector, self.window, time)?;
        let start = end - width;
        let lookback = self.window.lookback;
        let ahead = if smooth { lookback } else { 0 };
        let read = Span {
            end: end + ahead,
            width: width + lookback + ahead,
            last: false,
        };
        let (mut series, mut histograms) = self.select(selector, read)?;
        series.retain(|_, points| {
            *points = bounded(points, (start, end), smooth, function);
            !points.is_empty()
        });
        if !histograms.is_empty() && function.is_empty() {
            return Err(validation(&format!(
                "{} modifier is not supported with histograms",
                if smooth { "smoothed" } else { "anchored" }
            )));
        }
        histograms.retain(|_, points| {
            *points = histogram::bounded(points, (start, end), smooth, function);
            !points.is_empty()
        });
        Ok(Ranges {
            series,
            histograms,
            end,
            width,
        })
    }
}

/// The samples of a range with one at each of its bounds.
fn bounded(
    points: &[(i64, f64)],
    (start, end): (i64, i64),
    smooth: bool,
    function: &str,
) -> Vec<(i64, f64)> {
    let first = points.partition_point(|point| point.0 <= start);
    let last = points.partition_point(|point| point.0 < end);
    if first == points.len() || (points[0].0 > end && !function.is_empty()) {
        return vec![];
    }
    let restarts = Growth::of_function(function).is_some_and(Growth::is_of_counter);
    // The value at a bound that stands before the sample `next`.
    let value = |next: usize, bound: i64| {
        if next == 0 {
            return points[0].1;
        }
        let (before, mut from) = points[next - 1];
        if next == points.len() || before == bound {
            return from;
        }
        let (after, to) = points[next];
        if after == bound {
            return to;
        }
        if !smooth {
            return from;
        }
        if to < from && restarts {
            from = 0.;
        }
        from + (to - from) * (bound - before) as f64 / (after - before) as f64
    };
    let inside = points.get(first..last).unwrap_or_default();
    let mut bounded = Vec::with_capacity(inside.len() + 2);
    bounded.push((start, value(first, start)));
    bounded.extend_from_slice(inside);
    bounded.push((end, value(last, end)));
    bounded
}

#[cfg(test)]
mod tests {
    use super::bounded;

    #[test]
    fn a_range_of_no_length_has_a_sample_at_each_bound() {
        let points = [(0, 1.), (5, 2.), (10, 3.)];
        assert_eq!(bounded(&points, (5, 5), true, "rate"), [(5, 2.), (5, 2.)]);
    }

    #[test]
    fn a_range_beside_the_samples_is_empty() {
        assert!(bounded(&[(5, 1.)], (0, 1), false, "rate").is_empty());
        assert!(bounded(&[(5, 1.)], (6, 7), true, "").is_empty());
        assert_eq!(bounded(&[(5, 1.)], (0, 1), false, "").len(), 2);
    }
}
