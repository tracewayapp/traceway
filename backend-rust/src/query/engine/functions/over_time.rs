//! Functions that reduce the samples of a range to one value.

use std::{collections::BTreeSet, mem};

use promql_parser::parser::Expr;

use super::absent;
use crate::{
    error::{Result, validation},
    query::{
        Labels,
        engine::{
            eval::{Eval, Found, bare, unnamed},
            growth::Growth,
            histogram::{self, Reduced},
            ranges::Ranges,
            statistics::{Statistic, Trend, quantile},
        },
    },
};

const COUNTER_SUFFIXES: [&str; 4] = ["_total", "_sum", "_count", "_bucket"];

impl Eval<'_> {
    /// `range` is the one of the arguments the function reduces.
    pub fn over_time(
        &mut self,
        function: &str,
        args: &[&Expr],
        range: &Expr,
        time: i64,
    ) -> Result<Found> {
        let parameter = match (function, args) {
            ("quantile_over_time", [rank, ..]) => self.scalar(rank, time)?,
            ("predict_linear", [_, seconds, ..]) => self.scalar(seconds, time)?,
            _ => 0.,
        };
        let Ranges {
            mut series,
            mut histograms,
            end,
            width,
        } = self.ranges(range, time)?;
        match function {
            "absent_over_time" if series.is_empty() && histograms.is_empty() => {
                return Ok(absent(range));
            }
            "absent_over_time" => return Ok(Found::default()),
            // What the samples are does not matter to these.
            "present_over_time" | "count_over_time" => {
                for (labels, points) in mem::take(&mut histograms) {
                    let points = points.into_iter().map(|(at, _)| (at, 0.));
                    series.entry(labels).or_default().extend(points);
                }
            }
            "quantile_over_time" if !series.is_empty() => self.notes.check_quantile(parameter),
            "rate" | "increase" => {
                let name = series.keys().next().and_then(|m| m.get("__name__"));
                if let Some(name) = name
                    && !COUNTER_SUFFIXES.iter().any(|suffix| name.ends_with(suffix))
                {
                    self.notes.inform(format_args!(
                        "metric might not be a counter, name does not end in _total/_sum/_count/_bucket: {name:?}"
                    ));
                }
            }
            _ => {}
        }
        let relabeled = |labels: Labels| match function {
            "first_over_time" | "last_over_time" => labels,
            _ => unnamed(labels),
        };
        let mut found = Found::default();
        for (labels, points) in series {
            if let Some(number) = reduce(function, &points, (end, width), parameter)? {
                found.numbers.push((relabeled(labels), number));
            }
        }
        self.warn_of_counters(function, range, &histograms);
        for (labels, points) in histograms {
            match histogram::reduce(function, &points, (end, width)) {
                None => {}
                Some(Reduced::Histogram(histogram)) => {
                    found.histograms.insert(relabeled(labels), histogram);
                }
                Some(Reduced::Number(number)) => found.numbers.push((relabeled(labels), number)),
            }
        }
        Ok(found)
    }

    /// Every stored distribution is a counter, which `delta` is not for.
    fn warn_of_counters(
        &mut self,
        function: &str,
        range: &Expr,
        histograms: &histogram::Histograms,
    ) {
        let stored = match range {
            Expr::Subquery(subquery) => matches!(bare(&subquery.expr), Expr::VectorSelector(_)),
            _ => true,
        };
        if !stored || !matches!(function, "delta" | "idelta") {
            return;
        }
        let compared = histograms.iter().filter(|(_, points)| points.len() > 1);
        let names: BTreeSet<_> = compared.filter_map(|(m, _)| m.get("__name__")).collect();
        for name in names {
            self.notes.warn(format_args!(
                "this native histogram metric is not a gauge: {name:?}"
            ));
        }
    }
}

/// `None` when there are not enough samples.
fn reduce(
    function: &str,
    points: &[(i64, f64)],
    (end, width): (i64, i64),
    parameter: f64,
) -> Result<Option<f64>> {
    if points.is_empty() {
        return Ok(None);
    }
    if let Some(growth) = Growth::of_function(function) {
        return Ok(growth.of(points, end, width));
    }
    let count = |differs: fn(f64, f64) -> bool| {
        let pairs = points.windows(2);
        Some(pairs.filter(|pair| differs(pair[0].1, pair[1].1)).count() as f64)
    };
    let values = || points.iter().map(|point| point.1).collect::<Vec<_>>();
    Ok(match function {
        "quantile_over_time" => Some(quantile(parameter, values())),
        "deriv" => Trend::of(points, end).map(|trend| trend.slope),
        "predict_linear" => Trend::of(points, end).map(|trend| trend.at(parameter)),
        "resets" => count(|before, after| after < before),
        "changes" => count(|before, after| after != before && !(after.is_nan() && before.is_nan())),
        _ => {
            let statistic = Statistic::of_function(function)
                .ok_or_else(|| validation("unsupported range function"))?;
            Some(statistic.of(&values()))
        }
    })
}
