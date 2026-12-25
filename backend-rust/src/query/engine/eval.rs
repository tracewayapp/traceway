//! Evaluates an expression at one time after another.

use std::{collections::BTreeSet, mem, time::Instant};

use promql_parser::parser::{Expr, VectorSelector, value::ValueType};

use super::{
    Outcome,
    histogram::{Histograms, Values},
    notes::Notes,
    store::Store,
    times,
};
use crate::{
    error::{Result, err, validation},
    models::metric::Pick,
    query::{Labels, Series, Vector, Window, promql::matchers},
};

/// How many samples a query may read, counting one again for each time it is evaluated at.
const MAX_SAMPLES: usize = 10_000_000;

pub enum Samples<'a> {
    /// The query has no selector.
    None,
    Stored(Box<Store<'a>>),
    /// Series a selector names.
    Given(&'a Series),
}

pub struct Eval<'a> {
    samples: Samples<'a>,
    pub window: &'a Window,
    /// The function whose argument is evaluated, or none within an operator.
    pub function: &'static str,
    left: usize,
    deadline: Instant,
    pub notes: Notes,
    /// Whether a selector names no metric, so that dropping the names can make two series one.
    unnamed: bool,
}

/// The value of an expression at one time.
#[derive(Default)]
pub struct Found {
    pub numbers: Vector,
    pub histograms: Values,
}

impl From<Vector> for Found {
    fn from(numbers: Vector) -> Self {
        let histograms = Values::new();
        Self {
            numbers,
            histograms,
        }
    }
}

impl From<f64> for Found {
    fn from(number: f64) -> Self {
        vec![(Labels::new(), number)].into()
    }
}

/// The samples a selector takes: those of the `width` milliseconds up to `end`, or the last one.
#[derive(Clone, Copy)]
pub struct Span {
    pub end: i64,
    pub width: i64,
    pub last: bool,
}

impl Span {
    fn of<'p, T>(&self, points: &'p [(i64, T)]) -> &'p [(i64, T)] {
        let from = points.partition_point(|point| point.0 <= self.end - self.width);
        let to = points.partition_point(|point| point.0 <= self.end);
        if to <= from {
            &[]
        } else {
            &points[if self.last { to - 1 } else { from }..to]
        }
    }
}

pub fn bare(mut expr: &Expr) -> &Expr {
    while let Expr::Paren(paren) = expr {
        expr = &paren.expr;
    }
    expr
}

pub fn unnamed(mut labels: Labels) -> Labels {
    labels.remove("__name__");
    labels
}

impl<'a> Eval<'a> {
    pub fn new(samples: Samples<'a>, window: &'a Window) -> Self {
        Self {
            samples,
            window,
            function: "",
            left: MAX_SAMPLES,
            deadline: Instant::now() + window.timeout,
            notes: Notes::default(),
            unnamed: false,
        }
    }

    pub fn run(mut self, expr: &Expr) -> Result<Outcome> {
        let mut outcome = Outcome::default();
        if expr.value_type() == ValueType::Matrix {
            let ranges = self.ranges(expr, self.window.end)?;
            outcome.series = ranges.series;
            outcome.histograms = ranges.histograms;
        } else {
            for time in (self.window.start..=self.window.end).step_by(self.window.step as usize) {
                let found = self.at(expr, time)?;
                for (labels, histogram) in found.histograms {
                    let points = outcome.histograms.entry(labels).or_default();
                    points.push((time, histogram));
                }
                for (labels, number) in found.numbers {
                    let points = outcome.series.entry(labels).or_default();
                    points.push((time, number));
                }
            }
        }
        outcome.notes = self.notes;
        if let Samples::Stored(store) = self.samples {
            outcome.notes.add_warnings(store.into_warnings());
        }
        Ok(outcome)
    }

    /// The numbers and the histograms of an expression, whose operands are read once for both.
    pub fn at(&mut self, expr: &Expr, time: i64) -> Result<Found> {
        if Instant::now() > self.deadline {
            return Err(err(503, "query timed out"));
        }
        let expr = bare(expr);
        let found = self.evaluate(expr, time)?;
        if self.unnamed && !matches!(expr, Expr::VectorSelector(_)) {
            let mut seen = BTreeSet::new();
            if !found.numbers.iter().all(|(labels, _)| seen.insert(labels)) {
                return Err(repeated_labels());
            }
        }
        Ok(found)
    }

    fn evaluate(&mut self, expr: &Expr, time: i64) -> Result<Found> {
        match expr {
            Expr::NumberLiteral(literal) => Ok(literal.val.into()),
            Expr::VectorSelector(selector) => {
                let (series, histograms) = self.last(selector, time)?;
                let numbers = series.into_iter();
                let histograms = histograms.into_iter();
                Ok(Found {
                    numbers: numbers.map(|(m, points)| (m, points[0].1)).collect(),
                    histograms: histograms
                        .filter_map(|(m, mut points)| Some((m, points.pop()?.1)))
                        .collect(),
                })
            }
            Expr::Call(call) => self.inside(call.func.name, |eval| eval.call(call, time)),
            Expr::Unary(unary) => {
                let found = self.at(&unary.expr, time)?;
                let numbers = found.numbers.into_iter();
                let histograms = found.histograms.into_iter().map(|(m, mut histogram)| {
                    histogram.scale(-1.);
                    (unnamed(m), histogram)
                });
                Ok(Found {
                    numbers: numbers.map(|(m, number)| (unnamed(m), -number)).collect(),
                    histograms: histograms.collect(),
                })
            }
            // A rollup bucket stands for its minimum or maximum only where nothing else is between
            // the selector and the function that asks for it.
            Expr::Aggregate(aggregate) => self.inside("", |eval| eval.aggregate(aggregate, time)),
            Expr::Binary(binary) => self.inside("", |eval| eval.binary(binary, time)),
            _ => Err(validation("unsupported expression type")),
        }
    }

    fn inside<T>(
        &mut self,
        function: &'static str,
        run: impl FnOnce(&mut Self) -> Result<T>,
    ) -> Result<T> {
        let around = mem::replace(&mut self.function, function);
        let result = run(self);
        self.function = around;
        result
    }

    /// The last sample of each series a selector selects.
    pub fn last(&mut self, selector: &VectorSelector, time: i64) -> Result<(Series, Histograms)> {
        let span = Span {
            end: times::of_selector(selector, self.window, time)?,
            width: self.window.lookback,
            last: true,
        };
        self.select(selector, span)
    }

    pub fn select(
        &mut self,
        selector: &VectorSelector,
        span: Span,
    ) -> Result<(Series, Histograms)> {
        if !selector.matchers.or_matchers.is_empty() {
            return Err(validation(
                "matchers combined with \"or\" are not supported in a selector",
            ));
        }
        self.unnamed |= selector.name.is_none();
        let (mut series, mut histograms) = (Series::new(), Histograms::new());
        match &self.samples {
            Samples::None => {}
            Samples::Stored(store) => {
                let pick = Pick::of_function(self.function);
                let selected = store.select(&matchers(selector), pick)?;
                for (labels, points) in &selected.series {
                    let points = take(&mut self.left, span.of(points))?;
                    if !points.is_empty() {
                        series.insert(labels.clone(), points);
                    }
                }
                for (labels, points) in &selected.histograms {
                    let points = take(&mut self.left, span.of(points))?;
                    if !points.is_empty() {
                        histograms.insert(labels.clone(), points);
                    }
                }
            }
            Samples::Given(given) => {
                for (labels, points) in *given {
                    if labels.get("__name__") == selector.name.as_ref() {
                        let points = take(&mut self.left, span.of(points))?;
                        if !points.is_empty() {
                            series.insert(labels.clone(), points);
                        }
                    }
                }
            }
        }
        Ok((series, histograms))
    }

    pub fn spend(&mut self, samples: usize) -> Result<()> {
        spend(&mut self.left, samples)
    }
}

pub fn repeated_labels() -> crate::error::Error {
    validation("vector cannot contain metrics with the same labelset")
}

fn spend(left: &mut usize, samples: usize) -> Result<()> {
    let rest = left.checked_sub(samples);
    *left = rest.ok_or_else(|| validation("too many query samples"))?;
    Ok(())
}

fn take<T: Clone>(left: &mut usize, points: &[(i64, T)]) -> Result<Vec<(i64, T)>> {
    spend(left, points.len())?;
    Ok(points.to_vec())
}
